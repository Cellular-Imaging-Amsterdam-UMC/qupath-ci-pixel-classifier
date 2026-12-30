package qupath.ext.cipixel;

import com.google.gson.Gson;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;
import qupath.lib.scripting.QP;
import qupath.opencv.ml.pixel.PixelClassifiers;

import java.awt.image.BufferedImage;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowPixelsTest {
    @BeforeAll
    static void initializeQuPath() {
        QP.getProject();
    }

    @Test
    void splitsDetectionsAndMeasuresOnlyNewObjectsInTheSelectedRegion() throws Exception {
        try (var image = fixture()) {
            var parent = PathObjects.createAnnotationObject(ROIs.createRectangleROI(3, 3, 60, 38, ImagePlane.getDefaultPlane()));
            image.getHierarchy().addObject(parent);
            var original = PathObjects.createDetectionObject(ROIs.createRectangleROI(4, 4, 3, 3, ImagePlane.getDefaultPlane()));
            image.getHierarchy().addObjectBelowParent(parent, original, false);
            var classifier = PixelClassifiers.createThresholdClassifier(PixelCalibration.getDefaultInstance(), 0, 100,
                    PathClass.fromString("Ignore*"), PathClass.fromString("Signal"));
            var settings = new WorkflowPixels.Settings("Threshold", true, 0, 0, WorkflowPixels.Region.CURRENT_SELECTION,
                    true, false, false, true, true);
            var created = WorkflowPixels.createObjects(image, classifier, settings, Set.of(parent.getID()), () -> false, () -> {});
            assertEquals(2, created.size());
            assertTrue(created.stream().allMatch(object -> object.isDetection() && object.getParent() == parent));
            assertEquals(Set.copyOf(created), image.getHierarchy().getSelectionModel().getSelectedObjects());
            assertTrue(created.stream().allMatch(object -> object.getMeasurementList().getNames().stream()
                    .anyMatch(name -> name.startsWith("Area "))));
            assertTrue(created.stream().allMatch(object -> object.getMeasurementList().getNames().stream()
                    .anyMatch(name -> name.endsWith(": Mean"))));
            assertTrue(original.getMeasurementList().isEmpty());
        }
    }

    @Test
    void replacesExistingObjectsAndIncludesIgnoredClassesWithoutAddingMeasurements() throws Exception {
        try (var image = fixture()) {
            var original = PathObjects.createAnnotationObject(ROIs.createRectangleROI(5, 5, 6, 6, ImagePlane.getDefaultPlane()));
            image.getHierarchy().addObject(original);
            var ignored = PathClass.fromString("Ignore*");
            var classifier = PixelClassifiers.createThresholdClassifier(PixelCalibration.getDefaultInstance(), 0, 100,
                    ignored, PathClass.fromString("Signal"));
            var settings = new WorkflowPixels.Settings("Threshold", false, 0, 0, WorkflowPixels.Region.FULL_IMAGE,
                    false, true, true, true, false);
            var created = WorkflowPixels.createObjects(image, classifier, settings, Set.of(), () -> false, () -> {});
            assertFalse(image.getHierarchy().getAnnotationObjects().contains(original));
            assertEquals(2, created.size());
            assertTrue(created.stream().allMatch(object -> object.isAnnotation() && object.getMeasurementList().isEmpty()));
            assertTrue(created.stream().anyMatch(object -> ignored.equals(object.getPathClass())));
        }
    }

    @Test
    void preservesLegacySettingsAndNeverFallsBackToTheFullImageForAnEmptySelection() throws Exception {
        var settings = new Gson().fromJson("""
                {"classifier":"Threshold","detections":false,"minimumArea":5,"minimumHole":9}
                """, WorkflowPixels.Settings.class);
        assertEquals(WorkflowPixels.Region.FULL_IMAGE, settings.region());
        assertFalse(settings.measurements());
        assertEquals(WorkflowPixels.MeasurementMode.CLASSIFIER, settings.measurementMode());
        assertThrows(IllegalArgumentException.class, () -> WorkflowPixels.validateRunSettings(
                com.google.gson.JsonParser.parseString("{\"measurementMode\":\"UNKNOWN\"}").getAsJsonObject()));
        assertTrue(WorkflowPixels.Settings.defaults().measurements());
        try (var image = fixture()) {
            var classifier = PixelClassifiers.createThresholdClassifier(PixelCalibration.getDefaultInstance(), 0, 100,
                    PathClass.fromString("Ignore*"), PathClass.fromString("Signal"));
            var selection = new WorkflowPixels.Settings("Threshold", false, 0, 0, WorkflowPixels.Region.CURRENT_SELECTION,
                    false, true, false, false, false);
            assertThrows(IllegalArgumentException.class,
                    () -> WorkflowPixels.createObjects(image, classifier, selection, Set.of(), () -> false, () -> {}));
            assertTrue(image.getHierarchy().getAnnotationObjects().isEmpty());
        }
    }

    @Test
    void fullResolutionDoesNotChangeTheMaskOrTheSelection() throws Exception {
        var plane = ImagePlane.getDefaultPlane();
        var calibration = PixelCalibration.getDefaultInstance().createScaledInstance(2, 2);
        var classifier = PixelClassifiers.createThresholdClassifier(calibration, 0, 100,
                PathClass.fromString("Ignore*"), PathClass.fromString("Signal"));
        double predictedArea = 0;
        for (var mode : WorkflowPixels.MeasurementMode.values()) {
            try (var image = fixture()) {
                var old = PathObjects.createAnnotationObject(ROIs.createRectangleROI(0, 0, 100, 64, plane));
                var detection = PathObjects.createDetectionObject(ROIs.createRectangleROI(1, 1, 3, 3, plane));
                image.getHierarchy().addObjects(java.util.List.of(old, detection));
                var settings = new WorkflowPixels.Settings("Threshold", false, 0, 0, WorkflowPixels.Region.FULL_IMAGE,
                        false, false, false, true, true, mode);
                var gson = new Gson();
                assertEquals(settings, gson.fromJson(gson.toJson(settings), WorkflowPixels.Settings.class));
                var created = WorkflowPixels.createObjects(image, classifier, settings, Set.of(), () -> false, () -> {});
                assertEquals(1, created.size());
                var obj = created.getFirst();
                if (mode == WorkflowPixels.MeasurementMode.CLASSIFIER) predictedArea = obj.getROI().getArea();
                assertEquals(predictedArea, obj.getROI().getArea());
                assertEquals(Set.copyOf(created), image.getHierarchy().getSelectionModel().getSelectedObjects());
                assertEquals(mode == WorkflowPixels.MeasurementMode.FULL_RESOLUTION_WITH_ANNOTATIONS,
                        !old.getMeasurementList().isEmpty());
                assertTrue(detection.getMeasurementList().isEmpty());
                var key = obj.getMeasurementList().getNames().stream().filter(n -> n.endsWith(": Max")).findFirst().orElseThrow();
                if (mode != WorkflowPixels.MeasurementMode.CLASSIFIER)
                    assertEquals(255, obj.getMeasurementList().get(key));
            }
        }
    }

    private static ImageData<BufferedImage> fixture() {
        var image = new BufferedImage(100, 64, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 10; y < 24; y++)
            for (int x : new int[]{10, 40, 75})
                for (int i = x; i < x + 12; i++)
                    image.getRaster().setSample(i, y, 0, 200);
        image.getRaster().setSample(14, 14, 0, 255);
        return new ImageData<>(new WrappedBufferedImageServer("workflow pixel fixture", image));
    }
}
