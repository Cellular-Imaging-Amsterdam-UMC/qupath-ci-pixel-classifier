// SPDX-FileCopyrightText: 2026 CI Pixel Classifier contributors
// SPDX-FileCopyrightText: 2018 - 2025 QuPath developers, The University of Edinburgh
// SPDX-License-Identifier: GPL-3.0-or-later
// Upstream reference: QuPath 0.7.0 PixelClassifierPane and PixelClassifierUI.
// Adapted for CI Pixel Classifier on 2026-11-25. See THIRD-PARTY-NOTICES.txt.

package qupath.ext.cipixel;

import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.value.ChangeListener;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Slider;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.lib.classifiers.pixel.PixelClassifier;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.viewer.RegionFilter.StandardRegionFilters;
import qupath.process.gui.commands.ml.PixelClassifierUI;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static qupath.ext.cipixel.TrainingEditor.*;

final class ClassifierLoader {
    private record Selection(NativeClassifierIO.Imported imported, String source, String projectName) {}

    private static final Logger logger = LoggerFactory.getLogger(ClassifierLoader.class);
    private final QuPathGUI qupath;
    private final ClassifierWorkspace trainer;
    private final ViewerPrediction prediction = new ViewerPrediction();
    private final SimpleObjectProperty<PixelClassifier> active = new SimpleObjectProperty<>();
    private final SimpleObjectProperty<PixelClassifier> applicable = new SimpleObjectProperty<>();
    private final SimpleStringProperty savedName = new SimpleStringProperty();
    private final ChangeListener<Object> imageChanged = (v, o, n) -> refreshPrediction();
    private final ChangeListener<Object> projectChanged = (v, o, n) -> populateProjectNames();
    private final java.util.concurrent.Executor worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "ci-pixel-classifier-loader");
        thread.setDaemon(true);
        return thread;
    });

    private Stage stage;
    private ImageDataRef workflow;
    private javafx.stage.Window workflowOwner;
    private WorkflowPixels.Settings workflowResult;

    private record ImageDataRef(qupath.lib.images.ImageData<java.awt.image.BufferedImage> image,
                                WorkflowPixels.Settings previous) {}
    private ComboBox<String> projects;
    private Label status;
    private Button edit;
    private Button browse;
    private Button reload;
    private Slider opacity;
    private CheckBox show;
    private Selection selection;
    private File previousFolder;
    private long revision;
    private boolean busy;

    ClassifierLoader(QuPathGUI qupath, ClassifierWorkspace trainer) {
        this.qupath = qupath;
        this.trainer = trainer;
    }

    static WorkflowPixels.Settings workflow(QuPathGUI qupath, javafx.stage.Window owner, qupath.lib.images.ImageData<java.awt.image.BufferedImage> image,
                                             WorkflowPixels.Settings previous) {
        var loader = new ClassifierLoader(qupath, null);
        loader.workflow = new ImageDataRef(image, previous);
        loader.workflowOwner = owner;
        loader.create();
        loader.populateProjectNames();
        if (previous != null && loader.projects.getItems().contains(previous.classifier()))
            loader.projects.setValue(previous.classifier());
        else if (!loader.projects.getItems().isEmpty())
            loader.projects.setValue(loader.projects.getItems().getFirst());
        if (loader.projects.getValue() != null && !loader.busy && loader.selection == null)
            loader.openProject(loader.projects.getValue());
        loader.stage.showAndWait();
        return loader.workflowResult;
    }

    void show() {
        if (stage == null)
            create();
        if (stage.isShowing()) {
            stage.toFront();
            return;
        }
        stage.show();
        qupath.projectProperty().addListener(projectChanged);
        qupath.imageDataProperty().addListener(imageChanged);
        qupath.viewerProperty().addListener(imageChanged);
        populateProjectNames();
    }

    void hide() {
        if (stage != null)
            stage.hide();
    }

    private void create() {
        stage = new Stage();
        stage.initOwner(workflowOwner == null ? qupath.getStage() : workflowOwner);
        stage.setTitle("CI Pixel Classifier · Load classifier" + (workflow == null ? "" : " · Workflow settings"));
        if (workflowOwner == qupath.getStage()) stage.initModality(javafx.stage.Modality.WINDOW_MODAL);
        stage.setMinWidth(415);
        WindowStyle.decorate(stage);

        projects = new ComboBox<>();
        projects.setMaxWidth(Double.MAX_VALUE);
        projects.setPromptText("Choose a saved classifier");
        projects.setId("load-project-classifier");
        projects.setOnAction(e -> {
            if (projects.getValue() != null)
                openProject(projects.getValue());
        });
        reload = CiUi.button("Refresh");
        reload.setOnAction(e -> populateProjectNames());
        browse = CiUi.button("Open JSON…");
        browse.setOnAction(e -> openFile());

        show = new CheckBox("Show prediction in viewer");
        show.setSelected(true);
        show.selectedProperty().addListener((v, o, n) -> refreshPrediction());
        var region = combo(StandardRegionFilters.values());
        region.setValue(StandardRegionFilters.IMAGE);
        region.valueProperty().addListener((v, o, n) -> prediction.setRegion(n));
        prediction.setRegion(region.getValue());
        opacity = new Slider(0, 1, .55);
        opacity.valueProperty().addListener((v, o, n) -> prediction.setOpacity(n.doubleValue()));
        var opacityLabel = note("");
        opacityLabel.textProperty().bind(opacity.valueProperty().multiply(100).asString("%.0f%%"));

        var actions = PixelClassifierUI.createPixelClassifierButtons(qupath.imageDataProperty(), applicable, savedName);
        if (actions instanceof GridPane grid) {
            grid.setHgap(5);
            grid.setVgap(5);
        }
        var projectSave = PixelClassifierUI.createSavePixelClassifierPane(qupath.projectProperty(), active, savedName);
        status = note("");
        status.setId("load-classifier-status");
        status.setMinWidth(0);
        status.setMinHeight(54);
        var statusTooltip = new Tooltip();
        statusTooltip.textProperty().bind(status.textProperty());
        status.setTooltip(statusTooltip);
        edit = CiUi.button("Edit…");
        edit.setId("edit-loaded-classifier");
        edit.setMinWidth(Region.USE_PREF_SIZE);
        edit.getStyleClass().add("primary");
        edit.setOnAction(e -> {
            var selected = selection;
            var projectName = savedName.get();
            hide();
            trainer.openForEditing(selected.imported(), selected.source(), projectName);
        });
        var footer = row(status, edit);
        footer.setAlignment(Pos.CENTER_LEFT);
        var sourceCard = card("Load classifier", field("Project classifier", projects, row(projects, reload, browse, CiGuide.help())));
        var root = new VBox(10, sourceCard, card("Preview", show, field("Prediction region", region),
                        field("Opacity", opacity, row(opacity, opacityLabel))),
                card("Apply classifier", actions, projectSave), footer);
        if (workflow != null) {
            browse.setVisible(false);
            browse.setManaged(false);
            var saved = workflow.previous() == null ? WorkflowPixels.Settings.defaults() : workflow.previous();
            var type = new ToggleGroup();
            var annotations = new RadioButton("Annotations");
            var detections = new RadioButton("Detections");
            annotations.setToggleGroup(type);
            detections.setToggleGroup(type);
            type.selectToggle(saved.detections() ? detections : annotations);

            var scope = combo(WorkflowPixels.Region.values());
            scope.setValue(saved.region());
            scope.setMaxWidth(Double.MAX_VALUE);
            var area = new TextField(Double.toString(saved.minimumArea()));
            var hole = new TextField(Double.toString(saved.minimumHole()));
            var areaUnits = note("Uses µm² on calibrated images and px² on uncalibrated images.");
            var split = option("Split objects", saved.split(), "Create a separate object for each connected region.");
            var delete = option("Delete existing objects", saved.deleteExisting(), "Remove all children of each processed region. Full image removes all existing objects.");
            var ignored = option("Create objects for ignored classes", saved.includeIgnored(), "Include classifier classes whose names end in an asterisk.");
            var select = option("Set new objects to selected", saved.selectNew(), "Select the new objects in open QuPath viewers.");
            var measurements = option("Add shape and intensity measurements", saved.measurements(),
                    "Measure shape and intensity on the routed image. The classifier resolution stays unchanged.");
            var measurementMode = combo(WorkflowPixels.MeasurementMode.values());
            measurementMode.setId("pixel-measurement-mode");
            measurementMode.setValue(saved.measurementMode());
            measurementMode.setMaxWidth(Double.MAX_VALUE);
            measurementMode.disableProperty().bind(measurements.selectedProperty().not());
            var scopeNote = note("Includes existing area annotations across the image, even outside the prediction region.");
            scopeNote.visibleProperty().bind(measurements.selectedProperty().and(measurementMode.valueProperty()
                    .isEqualTo(WorkflowPixels.MeasurementMode.FULL_RESOLUTION_WITH_ANNOTATIONS)));
            scopeNote.managedProperty().bind(scopeNote.visibleProperty());
            if (workflow.previous() == null) {
                ChangeListener<PixelClassifier> initialClassifier = new ChangeListener<>() {
                    @Override public void changed(javafx.beans.value.ObservableValue<? extends PixelClassifier> value,
                                                  PixelClassifier before, PixelClassifier after) {
                        if (after == null) return;
                        ignored.setSelected(WorkflowPixels.allClassesIgnored(after));
                        active.removeListener(this);
                    }
                };
                active.addListener(initialClassifier);
                ignored.setOnAction(event -> active.removeListener(initialClassifier));
            }
            var cancel = CiUi.button("Cancel");
            cancel.setOnAction(event -> stage.hide());
            footer.getChildren().setAll(cancel, edit);
            footer.setAlignment(Pos.CENTER_RIGHT);
            var objectOptions = new GridPane(14, 8);
            var leftColumn = new javafx.scene.layout.ColumnConstraints();
            var rightColumn = new javafx.scene.layout.ColumnConstraints();
            leftColumn.setPercentWidth(52);
            rightColumn.setPercentWidth(48);
            objectOptions.getColumnConstraints().setAll(leftColumn, rightColumn);
            objectOptions.addRow(0, split, delete);
            objectOptions.addRow(1, ignored, select);
            status.setMinHeight(0);
            var form = new VBox(10, sourceCard, card("Create objects",
                    field("New object type", annotations, row(annotations, detections)), field("Process in", scope),
                    row(field("Minimum object area", area), field("Minimum hole area", hole)), areaUnits,
                    objectOptions), card("Measurements", measurements, measurementMode, scopeNote), status);
            var scroll = new ScrollPane(form);
            scroll.setFitToWidth(true);
            scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            var screens = javafx.stage.Screen.getScreensForRectangle(workflowOwner.getX(), workflowOwner.getY(),
                    Math.max(1, workflowOwner.getWidth()), Math.max(1, workflowOwner.getHeight()));
            double availableHeight = (screens.isEmpty() ? javafx.stage.Screen.getPrimary() : screens.getFirst())
                    .getVisualBounds().getHeight();
            scroll.setPrefViewportHeight(Math.max(320, Math.min(availableHeight - 110, 620)));
            VBox.setVgrow(scroll, javafx.scene.layout.Priority.ALWAYS);
            var heading = new Label("CI Pixel Classifier", WindowStyle.iconView(26));
            heading.setGraphicTextGap(9);
            heading.setStyle("-fx-font-weight: bold; -fx-font-size: 1.15em;");
            root.getChildren().setAll(heading, scroll, footer);
            edit.setText("Save step");
            edit.setGraphic(null);
            CiUi.decorate(edit);
            edit.setOnAction(event -> {
                try {
                    double min = Double.parseDouble(area.getText()), minHole = Double.parseDouble(hole.getText());
                    if (!Double.isFinite(min) || min < 0 || !Double.isFinite(minHole) || minHole < 0)
                        throw new IllegalArgumentException();
                    workflowResult = new WorkflowPixels.Settings(projects.getValue(), detections.isSelected(), min, minHole,
                            scope.getValue(), split.isSelected(), delete.isSelected(), ignored.isSelected(),
                            select.isSelected(), measurements.isSelected(), measurementMode.getValue());
                    stage.hide();
                } catch (IllegalArgumentException invalid) {
                    status.setText("Enter non-negative areas.");
                }
            });
        }
        root.setPadding(new Insets(10));
        stage.setScene(WindowStyle.scene(root, workflow == null ? 495 : 590, -1));
        stage.setOnHidden(e -> {
            revision++;
            qupath.projectProperty().removeListener(projectChanged);
            qupath.imageDataProperty().removeListener(imageChanged);
            qupath.viewerProperty().removeListener(imageChanged);
            prediction.clear();
            selection = null;
            active.set(null);
            applicable.set(null);
            busy = false;
        });
    }

    private static CheckBox option(String label, boolean selected, String tooltip) {
        var option = new CheckBox(label);
        option.setSelected(selected);
        option.setWrapText(true);
        option.setTooltip(new Tooltip(tooltip));
        return option;
    }

    private void populateProjectNames() {
        revision++;
        busy = false;
        selection = null;
        projects.getSelectionModel().clearSelection();
        projects.getItems().clear();
        var project = qupath.getProject();
        if (project != null) {
            try {
                projects.getItems().setAll(project.getPixelClassifiers().getNames().stream().sorted().toList());
            } catch (IOException e) {
                reportError(e);
                return;
            }
        }
        refreshPrediction();
    }

    private void openProject(String name) {
        var project = qupath.getProject();
        if (project == null)
            return;
        var settings = workflow == null ? trainer.settingsForImport() : TrainingSettings.defaults(workflow.image());
        load(() -> new Selection(NativeClassifierIO.inspect(project.getPixelClassifiers().get(name),
                settings), name, name));
    }

    private void openFile() {
        var chooser = new FileChooser();
        chooser.setTitle("Open QuPath pixel classifier");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("QuPath pixel classifier", "*.json"));
        if (previousFolder != null && previousFolder.isDirectory())
            chooser.setInitialDirectory(previousFolder);
        File file = chooser.showOpenDialog(stage);
        if (file == null)
            return;
        previousFolder = file.getParentFile();
        projects.getSelectionModel().clearSelection();
        var settings = workflow == null ? trainer.settingsForImport() : TrainingSettings.defaults(workflow.image());
        load(() -> new Selection(NativeClassifierIO.read(file.toPath(), settings), file.getName(), ""));
    }

    private void load(Callable<Selection> operation) {
        long requested = ++revision;
        selection = null;
        busy = true;
        refreshPrediction();
        var task = new Task<Selection>() {
            @Override protected Selection call() throws Exception {
                return operation.call();
            }
        };
        task.setOnSucceeded(e -> {
            if (revision != requested)
                return;
            selection = task.getValue();
            busy = false;
            refreshPrediction();
            savedName.set(selection.projectName());
        });
        task.setOnFailed(e -> {
            if (revision == requested)
                reportError(task.getException());
        });
        worker.execute(task);
    }

    private void reportError(Throwable error) {
        logger.warn("Unable to load pixel classifier", error);
        busy = false;
        refreshPrediction();
        status.setText(error.getLocalizedMessage());
    }

    private void refreshPrediction() {
        var classifier = selection == null ? null : selection.imported().classifier();
        var image = workflow == null ? qupath.getImageData() : workflow.image();
        boolean compatible = classifier != null && image != null && classifier.supportsImage(image);
        active.set(classifier);
        applicable.set(compatible ? classifier : null);
        prediction.show(workflow == null && stage.isShowing() && show.isSelected() && compatible ? qupath.getViewer() : null,
                classifier, opacity.getValue());
        show.setDisable(!compatible);
        projects.setDisable(busy || projects.getItems().isEmpty());
        reload.setDisable(busy || qupath.getProject() == null);
        browse.setDisable(busy);
        edit.setDisable(classifier == null || busy);
        if (busy)
            status.setText("Reading classifier…");
        else if (selection == null)
            status.setText(projects.getItems().isEmpty() ? "Open a classifier JSON file." : "Choose a project classifier or open JSON.");
        else if (image == null)
            status.setText(selection.source() + "\nOpen an image to preview the classifier.");
        else if (workflow == null && !compatible)
            status.setText(selection.source() + "\nThe image channels are incompatible.");
        else
            status.setText(selection.source() + "\n" + selection.imported().description());
    }
}
