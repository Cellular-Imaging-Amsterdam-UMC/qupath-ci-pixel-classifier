package qupath.ext.cipixel;

import com.google.gson.*;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import qupath.lib.gui.QuPathGUI;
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
    private record Settings(String classifier, boolean detections, double minimumArea, double minimumHole) {}

    public static JsonObject configure(QuPathGUI gui, ImageData<BufferedImage> image, JsonObject old) throws Exception {
        var names = gui.getProject().getPixelClassifiers().getNames().stream().sorted().toList();
        if (names.isEmpty()) throw new IllegalArgumentException("Save a trained classifier in this QuPath project first.");
        var gson = new Gson();
        var saved = old.isEmpty() ? new Settings(names.getFirst(), false, 0, 0) : gson.fromJson(old, Settings.class);
        var dialog = new Dialog<JsonObject>();
        dialog.initOwner(gui.getStage());
        dialog.setTitle("CI Pixel Classifier · workflow settings");
        var classifier = new ComboBox<>(javafx.collections.FXCollections.observableArrayList(names));
        classifier.setValue(names.contains(saved.classifier()) ? saved.classifier() : names.getFirst());
        var detections = new CheckBox("Create detections");
        detections.setSelected(saved.detections());
        var area = new TextField(Double.toString(saved.minimumArea()));
        var hole = new TextField(Double.toString(saved.minimumHole()));
        var message = new Label();
        dialog.getDialogPane().setContent(new VBox(9, new Label("Project classifier"), classifier, detections,
                new Label("Minimum object area"), area, new Label("Minimum hole area"), hole, message));
        var save = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(save, ButtonType.CANCEL);
        dialog.getDialogPane().lookupButton(save).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                double min = Double.parseDouble(area.getText()), minHole = Double.parseDouble(hole.getText());
                if (!Double.isFinite(min) || min < 0 || !Double.isFinite(minHole) || minHole < 0)
                    throw new IllegalArgumentException();
                dialog.getDialogPane().setUserData(gson.toJsonTree(new Settings(classifier.getValue(),
                        detections.isSelected(), min, minHole)).getAsJsonObject());
            } catch (RuntimeException e) { message.setText("Enter non-negative areas."); event.consume(); }
        });
        dialog.setResultConverter(button -> button == save ? (JsonObject)dialog.getDialogPane().getUserData() : null);
        return dialog.showAndWait().orElse(null);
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
                    if (gui.getProject() != project || cancelled.getAsBoolean()) throw new CancellationException();
                    entry.saveImageData(data);
                    return null;
                });
                javafx.application.Platform.runLater(task);
                task.get();
            }
            progress.accept((double)(i+1)/images.size(), entry.getImageName() + " · Saved");
        }
        return images;
    }

    private WorkflowPixels() {}
}
