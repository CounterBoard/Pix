# Pix

Android companion app for aligning an original-resolution image over Telegram Pixel Battle and placing its cells through floating controls.

## Platform

- Android 16 / API 36 target.
- Android 10+ base install target; screenshot-based drawing requires API 30+.
- Kotlin 2.0.21, Android Gradle Plugin 8.9.1, Gradle 8.11.1, JDK 17.

## User workflow

1. Load an image. Pix preserves its original pixel dimensions.
2. Enter the number of game cells across the image. Grid height is calculated from the original aspect ratio; the aspect ratio is locked.
3. Pix downsamples the source to the logical grid, maps every cell to the nearest of the 16 game colors, and enlarges the pixel art back to the original dimensions with nearest-neighbour scaling.
3. Show the floating guide over Telegram.
4. Align the image visually to the game board. The guide draws low-contrast grid lines at the requested number of cells.
5. Tap the floating ▾ button to collapse or expand the template and toolbar. Drag that same button to move the template and toolbar in either state. Use minus / plus to scale, the lock button to fix the template position, and the opacity button to adjust transparency.
5. Draw a 5×5 L-shaped calibration marker on the board: five same-color cells vertically on the left and five horizontally along the bottom, sharing the lower-left corner cell. Leave the other sixteen cells in the 5×5 area empty. Tap the crosshair button in the floating controls to align the template's lower-left corner and infer horizontal and vertical game-cell size.
6. Press Start to begin, Pause to pause, or Stop to stop.

No live screen preview or manual two-point calibration screen is part of the workflow.

## High-resolution image and cell map

- The displayed guide is a pixelated, full-resolution bitmap: it contains exactly the requested number of logical blocks across and the aspect-ratio-derived number down.
- Each logical block is assigned the nearest of the 16 Pixel Battle colors.
- The pixelated bitmap is enlarged to the source image's original pixel dimensions using nearest-neighbour scaling; no blur or interpolated off-palette colors are introduced.
- The overlay and automation use the same prepared pixelated image, so each displayed block maps to one target color.

## Color matching

- Pix uses Delta E 76 in CIELAB (D65) to select the closest of the 16 game colors.
- Each logical image cell is averaged from the source image before palette matching. The logical grid is enlarged with nearest-neighbour scaling so no interpolated off-palette colors are introduced.

## Interface detection and manual setup

Before automated drawing can start, Pix requires a two-stage interface check:

1. With the Pixel Battle palette closed, Pix detects the main screen. It verifies the full-width horizontal separators, the framed «Онлайн» counter, the «Цвет» control and the «ПОСТАВИТЬ» button.
2. The user opens the palette. Pix then verifies the complete known 4×4 arrangement of sixteen color swatches and stores the grid geometry. The manual editor becomes available after the main-screen check so the user can correct the palette grid if needed. The template display button becomes available after the main-screen geometry is saved; palette verification is still required before automated drawing.

The canvas top boundary is placed just below the lower edge of the «Онлайн» counter, not at the separator below the MILTIPUNK header. The bottom boundary is the top edge of the coordinate / zoom HUD («x ~ • y ~ • ~%»), not the action bar; the left boundary excludes the vertical tool strip. The HUD is excluded from the drawable canvas as a whole, not only from individual taps. There is deliberately no manually adjustable right boundary: the canvas extends to the right edge of the detected play area. The changing coordinate / zoom HUD is excluded using its own detected outline; Pix measures its actual width rather than assuming a fixed player-name length. The floating Pix controls are excluded independently using their current on-screen bounds.

Button checks use geometry relative to the detected action bar. The stable white frame of «Цвет» is used for screen recognition, and the actual tap point targets the palette glyph. «ПОСТАВИТЬ» body visibility is separate from its active red state; the red probe is a separately stored region.

The palette is detected and edited as a single rectangle divided into four rows and four columns. Pix samples the sixteen known colors to verify the grid and computes each swatch's center from the grid rectangle. In the manual editor, the 16 cells are tinted with their corresponding Pixel Battle colors so the expected swatch order is visible. Moving or resizing the palette grid changes all sixteen target centers together; individual swatches are not edited independently.

The «Ручная настройка интерфейса» editor is always available, including when automatic recognition cannot identify any part of the main screen. The selected element list uses a dark, high-contrast style; the editor panel is compact and does not include duplicate auto-detection or palette-check actions. Resizable elements have four corner handles for scaling from the nearest corner. If no verified base profile exists, Pix opens an approximate starting layout using the current display dimensions. Only the currently selected target is highlighted. The user can move the upper, lower and left canvas boundaries, «Цвет», «ПОСТАВИТЬ», the red readiness probe and the whole 4×4 palette grid by dragging its outline; buttons, the red probe and the palette grid can be resized from any of four corner handles. There are no arrow or +/− adjustment controls. «Отменить» restores the previous committed edit; «Сбросить элемент» restores only the selected target to the geometry it had when the editor opened. The selection window is limited to the selected target and its handles rather than covering the whole display, so taps elsewhere pass through to the app below. The floating panel is translucent, draggable and collapsible to its header. After positioning the main elements, the user explicitly presses «Сохранить основную разметку»; only then does Pix treat the manual base geometry as configured. The template display button unlocks as soon as the compatible base geometry is saved; palette verification remains required before automated drawing, because the swatch coordinates must be confirmed. Geometry is stored as normalized screen fractions, so it scales with resolution changes while the display keeps approximately the same aspect ratio. Pix checks the saved profile against the current display shape before using its coordinates: a changed orientation or an aspect-ratio difference greater than 10% makes the old profile inactive rather than stretching taps into the wrong controls. The manual editor then opens with a fresh starting layout for the current screen and asks the user to confirm the new geometry. Manual edits are saved immediately. If the 4×4 palette rectangle is moved or resized after a successful palette check, that check is invalidated and must be repeated before automated drawing can start.

When checking the palette, Pix first tries automatic detection. If it cannot find the sixteen swatches, it checks the user-positioned 4×4 rectangle instead. Only a successful color check marks the palette as verified and unlocks automated drawing; showing the visual template requires only a saved, compatible base layout. The «Повторить авторасстановку» action rechecks the main screen and clears the previous palette verification; after it succeeds, the user opens the palette and repeats the palette check.

If the interface cannot be confidently located and no saved manual profile is available, Pix pauses rather than tapping guessed coordinates. A failed automatic re-scan does not erase a previously saved profile; the existing geometry remains available as a fallback only when it is compatible with the current screen shape.

## Automation

- Requires the user to enable Pix in Android Accessibility settings. The service uses user-visible accessibility gestures for taps and one-shot screenshots for screen-state and cell-color checks.
- The guide image is hidden briefly while a single screenshot is sampled, then shown again. No continuous screen stream or separate MediaProjection setup is used.
- Cell color is sampled before the cell is tapped at five interior points (center plus four diagonals); a strict majority must agree. Therefore grid lines, antialiased edges, or a single bad sample cannot decide the color.
- If a cell is darkened or ambiguous, Pix takes up to two additional fresh screenshots before pausing and reports the affected grid coordinates if recognition still fails.
- Accessibility screenshot requests are paced at a minimum 1.05-second interval. If Android still reports the screenshot-rate error, Pix retries with an increasing delay capped at five seconds instead of flooding the service or immediately stopping.
- The untouched canvas background visible in the screenshot is approximately #070710. Pix treats this as an unpainted cell, not as the palette's #0E1022 swatch and not as a selected-cell tint.
- If a selected cell is already darkened before Pix samples it, or if its color is not confidently one of the palette colors, Pix pauses rather than guessing.
- A mismatched cell is selected, the ЦВЕТ button is opened, the correct swatch is chosen, the palette is closed if it remains open, and ПОСТАВИТЬ is pressed.
- After tapping ПОСТАВИТЬ, Pix checks three adjacent points on the button's left edge (x=505, 510, 515; y=1294 in the 709×1536 reference frame). If the red #E50914 fill has disappeared, the tap is treated as accepted. If red remains, Pix records that cell as deferred and immediately continues with the next one instead of waiting for the button to change. This handles stored-pixel spending where the button can contract briefly and then return to red. The next full-board scan checks deferred cells together with cells whose colors were previously uncertain; a deferred cell is cleared only after its board color matches the template. The floating status shows the percentage of accessible cells confirmed correct, not simply the number of taps.
- Presence of the ПОСТАВИТЬ button is checked separately from its red active state. Pix samples a wider section of the button body, so the temporary contraction of the left red edge does not make the app report that the button is missing. After closing the palette, Pix retries transient button-visibility misses before stopping with E03.
- Progress is saved by cell index and the current interaction phase. Pause pauses and Start resumes without re-reading a cell that Pix already selected; Stop stops and resets progress.
- The floating toolbar's collapse control doubles as its drag handle: a tap toggles collapsed/expanded state, while a drag moves the overlay. The separate grip control has been removed.
- The crosshair button starts automatic alignment. Pix searches the board for the 5×5 L-shaped marker (nine occupied cells and sixteen empty cells) to obtain a coarse lower-left anchor and independent X/Y cell pitches. A second screenshot is captured with the guide still hidden; the marker must be independently found again and its position and pitch must agree with the first observation. If the second marker observation fails or the screen geometry changes between captures, calibration is rejected.
- Both hidden-guide screenshots are also examined for repeated canvas boundaries. The refiner uses grey grid strokes **and transitions between already-painted neighbouring Pixel Battle cells**; it estimates X and Y independently and only applies a grid-derived correction when both captures provide agreeing observations for that axis. This is how existing painted pixels can improve the fit far from the L marker. Grid visibility is zoom-dependent, so a missing grid fit is not itself a calibration failure.
- After applying the candidate geometry, Pix expands the guide and takes a separate post-placement screenshot with the template visible. The validator excludes the guide rectangle, HUD and Pix controls so the overlay cannot validate itself. Any independently visible axis is still checked strictly: confidence at least 55%, at least eight inliers, pitch error no greater than max(0.15 px, 2.5% of pitch), and origin error no greater than max(0.5 px, 5% of pitch). A conflicting or weak observed axis rejects the candidate. If one or both axes cannot be seen at the current zoom, the independently confirmed two-frame marker remains the basis for those axes instead of producing E07 solely because grid lines are invisible.
- During subsequent full-board drawing and protection scans, Pix continues to estimate the visible grid from the screenshots it already captures. It changes the overlay geometry only after two consecutive grid estimates agree, then eases the template toward the new X/Y geometry and resumes checking with the updated coordinates. This lets the overlay adapt to small alignment drift or changes in canvas scale over time without following a single noisy frame.
- The floating toolbar now shows a persistent status label. If screen recognition fails, the toast includes captured dimensions plus measured samples for the Цвет border and ПОСТАВИТЬ button, so the exact mismatch can be diagnosed on-device.
- Unexpected exceptions in a captured-frame callback are caught and displayed as a Pix status instead of silently killing the automation callback.
- Each drawing/alignment session has a generation ID. Delayed placement-button polls are ignored after pause, stop, service interruption, unbind, or a new run, preventing stale screenshot callbacks from advancing or overwriting reset progress.

## Processing performance and memory

- Source sampling reads image scanlines into a reusable row buffer, reducing per-pixel bitmap calls and temporary allocations.
- Pix checks image dimensions and available memory before decoding the full source image, then performs a second estimate before creating the full-resolution template.
- Images above 50 megapixels are rejected. Smaller images may also be rejected when the device does not have enough free memory for safe processing.

## Permissions

- Display over other apps: needed for the translucent guide and floating controls.
- Accessibility service: needed for screenshot checks and gesture dispatch. The user must explicitly enable it in Android Settings.

## Build

Open the project in Android Studio with Android 16 SDK Platform 36 installed, or run:

    gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug

GitHub Actions installs Android 16 SDK Platform 36, runs JVM tests, builds the debug APK, and uploads it as the Pix-debug artifact.

## Palette

The color values supplied for Pixel Battle are stored in PixelPalette. The screenshot-derived row-major 4×4 layout is stored in PaletteGrid.rows.
