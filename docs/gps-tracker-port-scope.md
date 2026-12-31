# GPS Tracker Kotlin Port Scope

## Product direction

Reimplement the selected Colota GPS tracking capabilities in native Kotlin and Jetpack Compose inside TimelineVoyager. Treat Colota as a functional reference; do not copy its source code or UI assets. Preserve TimelineVoyager's local-first data model, map-first workflow, Material 3 Expressive visual language, and existing import/export/backup behavior.

## In scope

- User-controlled continuous GPS recording in a foreground service, with clear running state and an immediate stop action.
- Reliable local recording across normal app backgrounding and process recreation, with explicit lifecycle and permission behavior.
- Tracking profiles and practical recording controls, designed around this app's location-history use case.
- Optional stationary pause/resume based on location speed and displacement, without activity-recognition or power-state collection.
- Geofences integrated with the map control panel. Provide one map entry point for viewing, adding, editing, and enabling/disabling geofences.
- Location history and trip segmentation controls that fit the existing map and statistics experience.
- Import location history from other applications and common portable formats, integrated with existing import validation and deduplication.
- Home-screen shortcuts for common tracking actions if the native Android implementation remains small and maintainable.
- Reuse the current local database, import/export flows, and backup schedule. Extend schema only when required and preserve upgrade safety.

## Explicitly out of scope

- Encrypted backup; use the existing backup and restore system.
- Offline maps in the initial port.
- A separate data dashboard/page.
- Battery, charging, or power-state collection and tracking conditions based on those signals.
- Per-day or per-trip export workflows.
- Sharing settings or public sharing features.
- Custom unit or time-format settings.
- Wallpaper/color customization beyond the existing system/theme behavior.
- Server connections, self-hosted sync, remote APIs, credentials, custom headers, or mTLS.

## UI structure

- Keep the map as the primary screen and preserve the current bottom sheet and glance metrics.
- Put tracking status and start/stop controls in the existing map control panel.
- Add a single geofence entry point on the map. Entering geofence mode exposes fence geometry and a focused fence list/actions in the same panel.
- Keep detailed tracking profile and permission controls in Settings.
- Use Material 3 components and the current expressive visual language: rounded grouped containers, strong status hierarchy, restrained motion, and the existing color tokens.

## Privacy and data rules

- GPS samples stay in the local database and are not sent to a server.
- The app does not request always-on background location; recording can survive ordinary app backgrounding and service process recreation, but is not automatically resumed after a device reboot.
- Request only permissions needed for user-enabled tracking; explain collection and stopping behavior in context.
- Do not collect battery, charging, or other power telemetry.
- Imported histories must continue through the existing parser validation and source-aware deduplication flow.

## Delivery stages

1. Tracking data lifecycle, permissions, foreground notification, start/stop state, and local persistence.
2. Track segmentation and tracking profiles relevant to the explicitly selected scope.
3. Map-integrated geofence management and pause/resume behavior.
4. Import compatibility for selected source-app formats and history edge cases.
5. Shortcuts, reliability checks, migration tests, privacy review, and emulator/device acceptance.

## Verification status — 2026-12-30

- Unit tests, `:app:assembleDebug`, and `:app:lintDebug` pass together after adding explicit runtime permission guards and moving the display-cutout theme item into `values-v27`.
- Pixel 6 API 35 emulator (`emulator-5554`): arm64 debug APK installed and launched; foreground location service entered foreground; emulator location callbacks were accepted and saved (9 points observed); the map showed both current coordinates and the most recently saved point/time; stop cleared active/desired state while preserving the last saved point.
- The emulator test used the emulator's configured location; it is not evidence of GPS reception while moving on physical hardware.
- `:app:connectedDebugAndroidTest` was not run. The command could target the connected OnePlus phone as well as the emulator, and the automatic approval review rejected that unconstrained device mutation. No test command was redirected around that check.
- Physical-device fresh fixes, motion-based stationary resume, geofence enter/exit on-device, service recovery after process kill, and backup restore on the emulator remain separate acceptance checks.
