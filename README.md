# Pix

Android companion app for preparing pixel-art templates and aligning them over Telegram Pixel Battle.

## Project status

Initial project bootstrap. The first milestone establishes the Android app structure and core image-processing model. Overlay alignment and game interaction will be implemented in subsequent milestones and must be validated on a real device.

## Planned capabilities

- Import an image from Android's photo picker.
- Resize to an exact pixel grid while preserving the source aspect ratio (the second dimension is calculated automatically).
- Quantize pixels to the Pixel Battle 16-color palette.
- Show a movable, scalable, translucent floating template over another app.
- Calibrate the template against the game board.
- Optional screen capture to inspect board cells.
- Assisted, sequential placement with a configurable delay, pause, stop, and recovery.

## Build

Open the project in Android Studio (AGP 8.7.3, Kotlin 2.0.21, compile SDK 35) and run the `app` configuration.

## Permissions and limitations

Overlay display, screen capture, and accessibility gestures require explicit Android user consent. Screen capture is session-based and must be started by the user. Android may restrict background execution, and game automation may be disallowed by the game operator's rules. The app will provide visible controls and stop safely when calibration or screen state is uncertain.

## Palette

`#0E1022 #FFFFFF #9CA3AF #374151 #22C55E #FACC15 #F97316 #EF4444 #14B8A6 #3B82F6 #6366F1 #A855F7 #06B6D4 #FDE047 #92400E #EC4899`
