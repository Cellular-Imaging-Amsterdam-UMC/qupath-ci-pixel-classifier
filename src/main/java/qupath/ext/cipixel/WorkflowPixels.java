package qupath.ext.cipixel;

import com.google.gson.*;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.opencv.ml.pixel.PixelClassifierTools;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.function.*;

public final class WorkflowPixels {
    record Settings(String classifier, boolean detections, double minimumArea, double minimumHole) {}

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
        if (config.isEmpty()) throw new IllegalArgumentException("Select a project pixel classifier before running.");
        var s = new Gson().fromJson(config, Settings.class);
        var classifier = project.getPixelClassifiers().get(s.classifier());
        for (int i = 0; i < images.size(); i++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var entry = images.get(i);
            var data = entry.readImageData();
            progress.accept((double)i/images.size(), entry.getImageName() + " · Classifying");
            try (var server = data.getServer()) {
                if (s.detections()) PixelClassifierTools.createDetectionsFromPixelClassifier(data, classifier, s.minimumArea(), s.minimumHole());
                else PixelClassifierTools.createAnnotationsFromPixelClassifier(data, classifier, s.minimumArea(), s.minimumHole());
                var task = new FutureTask<>(() -> {
                    if (cancelled.getAsBoolean() || gui != null && gui.getProject() != project) throw new CancellationException();
                    var open = gui == null ? List.<ImageData<BufferedImage>>of() :
                            gui.getViewerManager().getAllViewers().stream().map(QuPathViewer::getImageData)
                                    .filter(shown -> shown != null && entry.equals(project.getEntry(shown))).distinct().toList();
                    if (open.stream().anyMatch(ImageData::isChanged))
                        throw new IllegalStateException("Save " + entry.getImageName() + " before applying the pixel classifier.");
                    entry.saveImageData(data);
                    for (var shown : open) {
                        shown.getHierarchy().getSelectionModel().clearSelection();
                        shown.getHierarchy().setHierarchy(data.getHierarchy());
                        shown.setChanged(false);
                    }
                    return null;
                });
                if (gui == null) task.run(); else javafx.application.Platform.runLater(task);
                task.get();
            }
            progress.accept((double)(i+1)/images.size(), entry.getImageName() + " · Saved");
        }
        return images;
    }

    private WorkflowPixels() {}
}
