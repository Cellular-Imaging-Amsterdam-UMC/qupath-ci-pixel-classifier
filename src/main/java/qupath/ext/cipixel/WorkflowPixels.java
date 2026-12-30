package qupath.ext.cipixel;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import qupath.lib.analysis.features.ObjectMeasurements;
import qupath.lib.classifiers.pixel.PixelClassifier;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClassTools;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.roi.interfaces.ROI;
import qupath.opencv.ml.pixel.PixelClassifierTools;
import qupath.opencv.ml.pixel.PixelClassifierTools.CreateObjectOptions;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class WorkflowPixels {
    enum Region {
        FULL_IMAGE("Full image"), ANNOTATIONS("All annotations"), TMA_CORES("TMA cores"),
        CURRENT_SELECTION("Current viewer selection");

        private final String label;
        Region(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    enum MeasurementMode {
        CLASSIFIER("New objects at classifier resolution"),
        FULL_RESOLUTION("New objects at full resolution"),
        FULL_RESOLUTION_WITH_ANNOTATIONS("New objects and all annotations at full resolution");

        private final String label;
        MeasurementMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    record Settings(String classifier, boolean detections, double minimumArea, double minimumHole,
                    Region region, boolean split, boolean deleteExisting, boolean includeIgnored,
                    boolean selectNew, boolean measurements, MeasurementMode measurementMode) {
        Settings(String classifier, boolean detections, double minimumArea, double minimumHole, Region region,
                 boolean split, boolean deleteExisting, boolean includeIgnored, boolean selectNew, boolean measurements) {
            this(classifier, detections, minimumArea, minimumHole, region, split, deleteExisting,
                    includeIgnored, selectNew, measurements, MeasurementMode.CLASSIFIER);
        }

        Settings {
            if (measurementMode == null) measurementMode = MeasurementMode.CLASSIFIER;
            if (!Double.isFinite(minimumArea) || minimumArea < 0 || !Double.isFinite(minimumHole) || minimumHole < 0)
                throw new IllegalArgumentException("Enter non-negative areas.");
            if (region == null) region = Region.FULL_IMAGE;
        }

        static Settings defaults() {
            return new Settings(null, false, 0, 0, Region.FULL_IMAGE, false, false, false, false, true);
        }
    }

    public static void validateRunSettings(JsonObject config) {
        if (config.has("measurementMode")) {
            try {
                MeasurementMode.valueOf(config.get("measurementMode").getAsString());
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Select a valid pixel measurement mode.", invalid);
            }
        }
    }

    public static JsonObject configure(QuPathGUI gui, ImageData<BufferedImage> image, JsonObject old) throws Exception {
        return configure(gui, gui.getStage(), image, old);
    }

    public static JsonObject configure(QuPathGUI gui, javafx.stage.Window owner,
                                       ImageData<BufferedImage> image, JsonObject old) throws Exception {
        if (gui.getProject().getPixelClassifiers().getNames().isEmpty())
            throw new IllegalArgumentException("Save a trained classifier in this QuPath project first.");
        var gson = new Gson();
        var settings = ClassifierLoader.workflow(gui, owner, image, old.isEmpty() ? null : gson.fromJson(old, Settings.class));
        return settings == null ? null : gson.toJsonTree(settings).getAsJsonObject();
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        validateRunSettings(config);
        var settings = new Gson().fromJson(config, Settings.class);
        if (settings == null || settings.classifier() == null || settings.classifier().isBlank())
            throw new IllegalArgumentException("Select a project pixel classifier before running.");
        if (gui == null && settings.region() == Region.CURRENT_SELECTION)
            throw new IllegalArgumentException("Current viewer selection requires open QuPath viewers. Use Full image, All annotations or TMA cores headlessly.");
        var classifier = project.getPixelClassifiers().get(settings.classifier());
        if (!settings.includeIgnored() && allClassesIgnored(classifier))
            throw new IllegalArgumentException("Enable Create objects for ignored classes. All classifier classes are ignored.");
        for (int i = 0; i < images.size(); i++) {
            check(cancelled);
            var entry = images.get(i);
            Set<UUID> selectedIds = settings.region() == Region.CURRENT_SELECTION
                    ? onViewerThread(gui, () -> openImages(gui, project, entry).stream()
                            .flatMap(shown -> shown.getHierarchy().getSelectionModel().getSelectedObjects().stream())
                            .filter(WorkflowPixels::isArea).map(PathObject::getID).collect(Collectors.toSet()))
                    : Set.of();
            var data = entry.readImageData();
            double position = (double)i / images.size();
            progress.accept(position, entry.getImageName() + " · Classifying");
            try (var server = data.getServer()) {
                var created = createObjects(data, classifier, settings, selectedIds, cancelled,
                        () -> progress.accept(position, entry.getImageName() + " · Measuring objects"));
                onViewerThread(gui, () -> {
                    check(cancelled);
                    if (gui != null && gui.getProject() != project) throw new CancellationException();
                    var open = openImages(gui, project, entry);
                    if (open.stream().anyMatch(ImageData::isChanged))
                        throw new IllegalStateException("Save " + entry.getImageName() + " before applying the pixel classifier.");
                    entry.saveImageData(data);
                    for (var shown : open) {
                        var hierarchy = shown.getHierarchy();
                        hierarchy.getSelectionModel().clearSelection();
                        hierarchy.setHierarchy(data.getHierarchy());
                        if (settings.selectNew())
                            hierarchy.getSelectionModel().setSelectedObjects(created, null);
                        shown.setChanged(false);
                    }
                    return null;
                });
            }
            progress.accept((i + 1.0) / images.size(), entry.getImageName() + " · Saved");
        }
        return images;
    }

    static boolean allClassesIgnored(PixelClassifier classifier) {
        var labels = classifier.getMetadata().getClassificationLabels();
        return !labels.isEmpty() && labels.values().stream().allMatch(label -> label == null || PathClassTools.isIgnoredClass(label));
    }

    static List<PathObject> createObjects(ImageData<BufferedImage> data, PixelClassifier classifier, Settings settings,
            Set<UUID> selectedIds, BooleanSupplier cancelled, Runnable measuring) throws Exception {
        var hierarchy = data.getHierarchy();
        Collection<PathObject> parents = switch (settings.region()) {
            case FULL_IMAGE -> List.of(hierarchy.getRootObject());
            case ANNOTATIONS -> hierarchy.getAnnotationObjects().stream().filter(WorkflowPixels::isArea).toList();
            case TMA_CORES -> hierarchy.getTMAGrid() == null ? List.of() :
                    hierarchy.getTMAGrid().getTMACoreList().stream().filter(WorkflowPixels::isArea).map(PathObject.class::cast).toList();
            case CURRENT_SELECTION -> hierarchy.getAllObjects(false).stream()
                    .filter(object -> selectedIds.contains(object.getID()) && isArea(object)).toList();
        };
        if (parents.isEmpty())
            throw new IllegalArgumentException(data.getServer().getMetadata().getName() + " has no area objects for " + settings.region() + ".");
        if (!settings.detections() && parents.stream().anyMatch(PathObject::isDetection))
            throw new IllegalArgumentException("Choose annotation parent regions or create detections. QuPath cannot put annotations inside detections.");
        var options = new ArrayList<CreateObjectOptions>();
        if (settings.split()) options.add(CreateObjectOptions.SPLIT);
        if (settings.deleteExisting()) options.add(CreateObjectOptions.DELETE_EXISTING);
        if (settings.includeIgnored()) options.add(CreateObjectOptions.INCLUDE_IGNORED);
        // QuPath's selection identifies the newly created objects, including replacements.
        if (settings.selectNew() || settings.measurements()) options.add(CreateObjectOptions.SELECT_NEW);
        Function<ROI, PathObject> creator = settings.detections() ? PathObjects::createDetectionObject : roi -> {
            var object = PathObjects.createAnnotationObject(roi);
            object.setLocked(true);
            return object;
        };
        try (var prediction = PixelClassifierTools.createPixelClassificationServer(data, classifier)) {
            if (!PixelClassifierTools.createObjectsFromPredictions(prediction, hierarchy, parents, creator,
                    settings.minimumArea(), settings.minimumHole(), options.toArray(CreateObjectOptions[]::new))) {
                check(cancelled);
                throw new IllegalStateException("QuPath could not create objects from the pixel classifier.");
            }
            check(cancelled);
            var created = List.copyOf(hierarchy.getSelectionModel().getSelectedObjects());
            if (settings.measurements()) {
                // Expand only the measurement set. Selection and the returned creation list stay unchanged.
                var targets = new java.util.LinkedHashSet<>(created);
                if (settings.measurementMode() == MeasurementMode.FULL_RESOLUTION_WITH_ANNOTATIONS)
                    hierarchy.getAnnotationObjects().stream().filter(WorkflowPixels::isArea).forEach(targets::add);
                if (!targets.isEmpty()) measuring.run();
                var server = data.getServer();
                var statistics = EnumSet.allOf(ObjectMeasurements.Measurements.class);
                var compartments = List.of(ObjectMeasurements.Compartments.CELL);
                double downsample = settings.measurementMode() == MeasurementMode.CLASSIFIER
                        ? Math.max(1, prediction.getDownsampleForResolution(0)) : 1.0;
                for (var object : targets) {
                    check(cancelled);
                    ObjectMeasurements.addShapeMeasurements(object, server.getPixelCalibration());
                    ObjectMeasurements.addIntensityMeasurements(server, object, downsample, statistics, compartments);
                }
            }
            if (!settings.selectNew()) hierarchy.getSelectionModel().clearSelection();
            return created;
        }
    }

    private static boolean isArea(PathObject object) {
        return object.hasROI() && object.getROI().isArea() && !object.getROI().isEmpty();
    }

    private static List<ImageData<BufferedImage>> openImages(QuPathGUI gui, Project<BufferedImage> project,
            ProjectImageEntry<BufferedImage> entry) {
        if (gui == null) return List.of();
        return gui.getViewerManager().getAllViewers().stream().map(QuPathViewer::getImageData)
                .filter(shown -> shown != null && entry.equals(project.getEntry(shown))).distinct().toList();
    }

    private static <T> T onViewerThread(QuPathGUI gui, Callable<T> operation) throws Exception {
        if (gui == null || Platform.isFxApplicationThread()) return operation.call();
        var task = new FutureTask<>(operation);
        Platform.runLater(task);
        return task.get();
    }

    private static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private WorkflowPixels() {}
}
