---
name: qupath-ci-pixel-classifier
description: Apply a project pixel classifier, create annotations or detections, and optionally measure new objects.
---

# Pixel Classifier

Train or load and save the classifier in the QuPath project first. Use its name as `classifier` in a `PIXELS` step. Set `detections` to true for detections or false for annotations. `minimumArea` discards smaller regions, and `minimumHole` fills smaller holes. Values use each image's calibrated area units.

`region` can be `FULL_IMAGE`, `ANNOTATIONS`, `TMA_CORES` or `CURRENT_SELECTION`. Current selection requires saved area objects selected in open QuPath viewers. The other modes work headlessly. Optional boolean flags are `split`, `deleteExisting`, `includeIgnored`, `selectNew` and `measurements`. In full-image mode, deletion removes existing objects across the image. Confirm the intended scope before running a replacement. Enable measurements to add native shape and channel intensity measurements to the new objects, and connect `MEASUREMENTS` to Analysis.

Objects and measurements are saved on the routed project entries. Train and preview in the standalone CI Pixel Classifier workspace.

## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#pixel-classifier

- PIXELS (IMAGES → IMAGES, OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-pixels
