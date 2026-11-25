# Transsion Test Logger - TTL v2.2 (source update)

Native Android application using Kotlin, Jetpack Compose, Room, and Android platform PDF APIs.

## Included in this update

- Light/dark theme switch saved in app preferences.
- Automatic battery-drain test module with 10/20/30-minute sample intervals.
- User-configurable battery percentage stop target (0–99%).
- Battery percentage, timestamp, battery temperature (when available), and charging state saved to Room.
- Foreground monitoring service with persistent notification and partial wake lock to improve screen-off sampling reliability.
- Automatic target-reached completion notification, saved run history, battery trend chart, and elapsed/drain summary.
- Battery run export to XLSX, CSV, and PDF (PDF includes a trend chart and sample details).
- Report section no longer includes the “Compare two tests” tool.
- Test attachments accept images, videos, screenshots, and other documents; Android 10+ saves selected files to shared internal storage at `Documents/TTL/<Test Case Name>/`. Attachments are kept separate from Excel exports.
- Test and battery logging use a foreground service and partial wake lock to improve screen-off/background reliability; Android OEM restrictions can still affect timing.
- General test report CSV export in addition to existing XLSX/PDF exports.
- Bug report manager with issue title, module, severity, priority, reproduction steps, expected/actual result, notes/log path, status, search, and delete.
- Test-case search by name/notes, existing tag/date filters, duplicate test action, and existing edit/delete flow.
- Room database migration from v2 to v3, preserving existing test records.
- JSON backup now includes battery runs/samples and bug reports; restore merges these records as well.

## Build with Android Studio

1. Install Android Studio with Android SDK Platform 34 and JDK 17.
2. Open the `TestLogger` folder in Android Studio.
3. Let Gradle sync resolve the plugins and dependencies declared in `build.gradle.kts` and `app/build.gradle.kts`.
4. If Android Studio reports that the Gradle wrapper JAR is missing, choose **File → Sync Project with Gradle Files** after configuring a local Gradle 8.7 installation, or generate a wrapper with Gradle 8.7 from the project root using `gradle wrapper --gradle-version 8.7`.
5. Build with **Build → Make Project**, then **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
6. The debug APK is normally generated at `app/build/outputs/apk/debug/app-debug.apk`.

Command-line build (after installing/configuring Gradle 8.7 and Android SDK):

```bash
gradle assembleDebug
```

## Battery logger use

1. Open **Battery**.
2. Enter a run name, select 10, 20, or 30 minutes, and enter the stop threshold (for example, 20%).
3. Disconnect the charger for a proper idle-drain test, then tap **START SCREEN-OFF BATTERY LOGGING**.
4. Allow notification permission when requested. The persistent notification indicates active sampling.
5. The service records samples and stops automatically when the observed battery percentage is at or below the target, or tap **STOP BATTERY TEST** to end manually.
6. Select a saved run to view the trend chart and export XLSX, CSV, or PDF.

## Android background behavior notes

Android foreground services and a partial wake lock improve screen-off logging, but no app can guarantee exact wall-clock sampling under every OEM power manager, extreme battery saver mode, force-stop, reboot, or OS restriction. Sampling is scheduled at the configured interval and may be delayed by the system. The wake lock is released when the run ends or the service is destroyed.

## Notes / remaining integration

- Jira API integration and true cloud AI generation/root-cause analysis require a Jira instance/API credentials and an AI provider endpoint/key. This source update includes the local bug management workflow but does not embed secrets or pretend to call a remote AI service.
- The environment used to prepare this source archive did not have the Android SDK, Gradle executable, or Gradle wrapper JAR installed, so an Android APK build and device execution test could not be performed here. Build and validate on Android Studio before field use.


## Evidence attachments

When finishing a test, tap **Add attachment**, select one or more files, and TTL copies them to `Documents/TTL/<Test Case Name>/` on Android 10 and newer. Files are named with the test-case database ID and a timestamp to avoid collisions. No broad “all files access” permission is requested; the system document picker grants access only to the files the user selects. Android 8/9 uses the app-specific Documents folder under external app storage as a compatibility fallback. Attachments are not embedded in Excel reports.

## Background execution

The logger runs through an ongoing foreground service and partial wake lock while sampling. Keep TTL's notification permission enabled and set the device's battery/background app setting to unrestricted if the phone manufacturer aggressively suspends apps. Force-stop and some OEM power-management policies can still prevent restart; this cannot be guaranteed away by an app.

## v2.2.1 UI update
- Replaced the Run screen's Tags input with selectable DUT / REF device-role chips (DUT is the default).
- Added a manual Test Location Name field. The entered name is stored with the test and shown in history, PDF, CSV and Excel exports.
- Added Room database migration 4 -> 5 for `role` and `locationName`; existing tests are preserved and default to DUT.
- Kept existing GPS coordinates and weather collection unchanged. Historical tag data remains compatible, but the Tags field is no longer shown in the Run or finish/edit dialogs.
