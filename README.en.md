# TimelineVoyager Android

[简体中文](README.md) | **English**

**TimelineVoyager** is a local-first Android GPS track recording and map app. It is an unofficial native Android port of [TimelineVoyager](https://github.com/gitstq/TimelineVoyager).

## Screenshots

The screenshots below were captured in an Android emulator using randomly generated MOCK data; they do not represent real personal location records.

| Normal layer: tracks and discrete points | Hexagon layer: track heat and discrete points |
| --- | --- |
| ![Normal layer: tracks and discrete points](docs/screenshots/home.png) | ![Hexagon layer: track heat and discrete points](docs/screenshots/hexagon.png) |

| Heatmap: activity density | Settings |
| --- | --- |
| ![Heatmap: activity density](docs/screenshots/heatmap.png) | ![Settings](docs/screenshots/settings.png) |

## Usage

### Recording tracks

1. On first launch, grant location permission (choose "Allow all the time" for background location) and notification permission as prompted, then add this app to the battery optimization allowlist in system settings so background recording is not interrupted.
2. Open **Settings → Tracks → Recording settings** to adjust continuous GPS recording, sampling accuracy, speed zones and track line rules. Recording runs continuously by default and automatically reduces the sampling rate while stationary; there is no need to enable a separate "pause when stationary" option.
3. While recording, the notification shows `TimelineVoyager 记录中` or `TimelineVoyager 暂停中` depending on the app language setting. Notifications do not show badges; the persistent notification stays visible even when recording is paused by a geofence, making it easy to tell "paused" apart from "stopped by the system".
4. Tap the stop button on the left side of the map to stop recording; the notification is also removed.

### Map and exploration

- On first launch, once a location fix is available, the map automatically adjusts to the current location at zoom level 12. Tap the location button on the left to return to the current location at any time.
- The app infers stays and activity types from track points for statistics, playback and heatmap display.
- Tap the layer button in the upper-right corner to cycle through **Normal / Hexagon / Heatmap**. Heatmap and explored layers load automatically after switching.
- Tap **Explore** to view explored areas and administrative divisions. Tap an administrative division card to view details; the card can be dismissed by swiping down or by tapping empty space on the map.
- Tap **Playback** to replay tracks by time. Tap **Today** or **More** to filter tracks and statistics by all years, year, month or day.
- Pinch to zoom the map to show a scale bar on the right; it hides automatically about 3 seconds after you stop interacting.
- Tap a track on the map to view single-trip details. Trip details are colored by saved smoothed speed or Doppler speed according to the current speed zone configuration. Map tracks are colored by speed only in day view; year, month and all-years views use a single base track color.

### Geofences

1. Open **Settings → Tracks → Geofences** and tap to add a geofence.
2. Pick the center on the map, enter a name and radius, and save; you can enable, disable, edit or delete it in the list.
3. When an enabled geofence is entered, saving GPS points pauses automatically; geofences are shown as light-green circles on the map.

### Import, backup and export

Open **Settings → Data → Import & Export**:

- **Import files**: supports GPX, KML, TCX, GeoJSON, JSON and CSV. You can select multiple files and merge them incrementally; duplicate records are skipped automatically.
- **Photo EXIF and Google location data**: you can extract GPS coordinates from geotagged photos' EXIF data into GPX / GeoJSON and import them. Tag photo points when importing (set `properties.kind = "photo"` in GeoJSON, or `type` to `photo-exif` on a GPX track) so they are shown as discrete points without connecting lines. Google Takeout location exports (`Records.json` or Semantic Location History JSON) can also be imported directly via **Import files**.
- **Backup restore**: after choosing a full JSON backup, the app previews record count, types, time range and SHA-256 verification result. The current database is backed up automatically before restoring, and local data is not changed before you confirm.
- **Manual export**: choose **location data**, **config data**, or both.
  - Location data can be exported as JSON, GeoJSON, GPX or CSV, with filenames like `TimelineVoyager-location-<time>.*`.
  - Config data is exported as `TimelineVoyager-config-<time>.json`, containing app settings, track rules, sampling settings and geofences; it excludes location records and WebDAV passwords.
  - When both are selected, choose a single folder and both files are saved there together; when only one is selected, choose the save location for that single file.
- **Export schedule**: runs off, daily, weekly or monthly, using a **local folder** or **WebDAV cloud**. For WebDAV, enter the server URL, username and app password and tap "Save and test connection". On success the connection status shows a green "Connected" without a toast; if a later export fails it shows "Disconnected". Then browse and choose a cloud folder. After saving a schedule, the planned time, start time and finish time are shown. Scheduled backups are written to a `TimelineVoyagerBackup` subfolder under the destination, creating a new timestamped file each time without overwriting old backups.

### Settings and language

- The settings menu is ordered: **Data, Tracks, Map service, Permissions & background, Language & units**; Clear local data is always at the bottom.
- Under **Language & units**, choose Follow system, 中文 or English; the UI and notification text update immediately, and units can be switched between metric and imperial.
- **Permissions & background** lets you check location permission, notification permission and battery optimization status.
- **Map service** lets you choose an online map style or offline maps; the map appearance follows the system dark / light mode by default.
- To troubleshoot, tap the version information repeatedly at the bottom of settings to open diagnostic logs; coordinates in diagnostic logs are redacted to 2 decimal places (about a 1 km grid).
- Clearing local data also removes app-private residual data that may contain location information, including scene snapshots, rejected GPS fix logs, database backups and diagnostic logs; files you exported through the system file picker are not deleted.

### Data and network

- Location records, settings and logs are stored only on this device by default.
- Data is sent to a user-configured WebDAV server only when the user fills in and enables a WebDAV cloud schedule; WebDAV account and password are stored only on this device and are not included in config export files.
- Online map tiles come from the public OpenFreeMap instance and require a network connection; offline maps work without a network after download.

## Open-source license

- This project is released under the **GNU General Public License v3.0 (GPL-3.0-only)**; see [`LICENSE`](LICENSE) for the full terms.
- This project is an unofficial native Android port based on [TimelineVoyager](https://github.com/gitstq/TimelineVoyager); upstream copyright notices and the full MIT license are in [`NOTICE`](NOTICE) and [`licenses/`](licenses/).
- Third-party dependencies, bundled map styles and runtime services are listed in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md), with full license texts in [`licenses/`](licenses/).
