# Pix

Android companion app for preparing pixel-art templates and aligning them over Telegram Pixel Battle.

## Platform

- Android 10+ (minimum API 29).
- Android 16 / API 36 target.
- Android Gradle Plugin 8.9.1, Gradle 8.11.1, Kotlin 2.0.21, JDK 17.

## Current implementation

- Import an image using the Android content picker.
- Resize to a pixel grid with fixed aspect ratio; height is calculated from source dimensions.
- Quantize pixels to the Pixel Battle 16-color palette.
- Show a translucent floating template over another app. Its image is touch-through; a separate grip moves it.
- Start a user-consented MediaProjection session. On Android 14+, the system picker lets the user choose app content; select Telegram rather than the entire display so Pix's overlay is excluded from captured frames.
- Capture the selected app into an ImageReader, update a cached JPEG preview, and handle captured-content resize and visibility callbacks. When Telegram is hidden behind Pix, the service preserves the last good frame instead of replacing it with a blank capture.
- Calibrate the board from two tapped cell centers in the captured preview: the upper-left template cell and lower-right template cell. Pinch to zoom and drag to pan the preview before selecting the points.
- Save the calibration transform and status-bar offset for later touch-coordinate mapping.
- Analyze calibrated cell centers against the exact 16-color palette.

## Color-state handling

The supplied screenshots show a 4×4 palette window that dims the board behind it. A selected board cell may also appear darker after it is tapped.

Pix therefore applies separate rules:

- A clean reference frame is saved only when the user confirms that the palette is closed and no cell is selected.
- A broad dim layer is detected from the median brightness ratio of up to 256 calibrated board samples, including the near-black canvas background visible in the supplied screenshots. A single or small number of darkened cells cannot trigger the palette-open state.
- Frames classified as palette-open are not used to update cell colors.
- A selected cell's darkened sample is classified separately from an exact palette color. The last clean cell color remains cached and is not overwritten.
- The palette swatch lookup follows the screenshot's exact 4×4 arrangement.

The user must capture a clean reference after calibration before analyzing later frames. Screen capture is refreshed periodically while the user-approved session is active.

## Build

Open the project in Android Studio with Android 16 SDK Platform 36 installed, or run:

```bash
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions installs Android 16 SDK Platform 36, runs JVM unit tests, builds the debug APK, and uploads it as the `Pix-debug` artifact.

## Still to implement

- Automatic detection of a changed game coordinate/zoom state and calibration invalidation beyond capture-size changes.
- A full placement state machine with pause/resume and durable per-cell progress.
- Accessibility-driven taps for selecting palette swatches, board cells, and the game's Place button.
- Five-second pacing, completion confirmation, retry handling, and safe stop behavior.

## Permissions and limitations

Overlay display, foreground services, screen capture, and accessibility gestures require explicit user consent / enablement. Android requires user consent for every new MediaProjection session, and each projection token is single-use for creating a virtual display. The app pauses when screen state or calibration is uncertain. Automated interaction may be restricted by the game operator's rules.

## Palette

Supplied palette values (in the order provided):

`#0E1022 #FFFFFF #9CA3AF #374151 #22C55E #FACC15 #F97316 #EF4444 #14B8A6 #3B82F6 #6366F1 #A855F7 #06B6D4 #FDE047 #92400E #EC4899`

The screenshot-derived visual swatch order is documented in `PaletteGrid.rows`.
