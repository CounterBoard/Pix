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
- Show a translucent floating template over another app.
- A dedicated draggable grip moves the template; the image window is non-touchable so game-board taps pass through to Telegram.
- The overlay runs as a user-started foreground service with an ongoing notification.
- Palette model includes the exact 4×4 swatch arrangement visible in the supplied screenshots.

## Screen color recognition rules

The supplied screenshots show two distinct visual states:

1. On the regular board, cells can be sampled.
2. Opening the game's color palette dims the board behind the palette.

A selected board cell may also appear darker after it is tapped. Therefore:

- A cell's board color must be sampled from a clean board frame before selecting that cell.
- Frames captured while the game palette is open are not valid for board-color comparison.
- A later darkened sample must not overwrite the cached pre-selection color.
- A darkened shade is classified separately from a true palette match; it is never silently assigned to another palette color.
- If no clean observation exists yet, the cell remains unknown and must be sampled after returning to the regular board state.
- The screen-capture pipeline must hide or otherwise exclude Pix's own translucent template while sampling, so the template tint is not mistaken for the game's board color.

The app currently contains the reusable color-analysis, palette-grid, and stable-cell-cache logic with JVM unit tests. Live MediaProjection capture, coordinate calibration, and the placement state machine remain later milestones.

## Build

Open the project in Android Studio with Android 16 SDK Platform 36 installed, or run:

```bash
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions installs Android 16 SDK Platform 36, runs unit tests, and produces a debug APK artifact.

## Permissions and limitations

Overlay display and the foreground overlay service require explicit user approval / system permissions. Screen capture must be started by the user for each session and requires the `mediaProjection` foreground-service type when implemented. Accessibility gestures also require explicit user enablement. The app must pause when the game UI is in an uncertain state. Automated interaction may be restricted by the game operator's rules.

## Palette

Supplied palette values (in the order provided):

`#0E1022 #FFFFFF #9CA3AF #374151 #22C55E #FACC15 #F97316 #EF4444 #14B8A6 #3B82F6 #6366F1 #A855F7 #06B6D4 #FDE047 #92400E #EC4899`

The on-screen swatch grid order is documented separately in `PaletteGrid.rows`.
