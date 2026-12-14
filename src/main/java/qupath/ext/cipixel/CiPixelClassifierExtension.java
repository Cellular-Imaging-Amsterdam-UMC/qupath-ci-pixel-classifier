// SPDX-FileCopyrightText: 2026 CI Pixel Classifier contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package qupath.ext.cipixel;

import javafx.scene.control.Alert;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import javafx.scene.layout.VBox;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

public final class CiPixelClassifierExtension implements QuPathExtension {
    private static final String SOURCE = "https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-pixel-classifier";
    private ClassifierWorkspace workspace;

    @Override
    public void installExtension(QuPathGUI qupath) {
        if (workspace != null)
            return;
        workspace = new ClassifierWorkspace(qupath);
        var loader = new ClassifierLoader(qupath, workspace);
        var menu = CiUi.menuGroup("CI Pixel Classifier");
        var menuIcon = new javafx.scene.image.ImageView(new javafx.scene.image.Image(
                CiPixelClassifierExtension.class.getResourceAsStream("workflow-step.png")));
        menuIcon.setFitWidth(16);
        menuIcon.setFitHeight(16);
        menuIcon.setPreserveRatio(true);
        menu.setGraphic(menuIcon);
        var train = CiUi.item("Train classifier…");
        train.setGraphic(WindowStyle.iconView(16));
        train.setOnAction(e -> {
            loader.hide();
            workspace.show();
        });
        var load = CiUi.item("Load classifier…");
        load.setOnAction(e -> workspace.switchTo(loader::show));
        workspace.setLoader(() -> workspace.switchTo(loader::show));
        var batch = CiBatch.action(qupath, "CI Pixel Classifier", WorkflowPixels::configure, WorkflowPixels::run);
        menu.getItems().addAll(train, load, batch);
        qupath.getMenu("Extensions", true).getItems().add(menu);
        CiGuide.install(qupath, menu);
    }



    @Override
    public String getName() {
        return "CI Pixel Classifier";
    }

    @Override
    public String getDescription() {
        return "Train, preview, import and export native QuPath pixel classifiers.";
    }

    @Override
    public Version getQuPathVersion() {
        return Version.parse("0.7.0");
    }
}
