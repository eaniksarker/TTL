# TTL — Android Diagnostics & Battery Telemetry App

[![GitHub Repo](https://img.shields.io/badge/GitHub-eaniksarker%2FTTL-181717?style=flat-square&logo=github)](https://github.com/eaniksarker/TTL)
![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android&logoColor=white)
![UI](https://img.shields.io/badge/UI-Liquid%20Glass-4F9CF9?style=flat-square)
![Exports](https://img.shields.io/badge/Exports-Excel%20%7C%20CSV%20%7C%20PDF-1E40AF?style=flat-square)


**TTL** is a modern Android diagnostic and battery telemetry application built with a **Liquid Glass** interface. Designed for accurate, uninterrupted hardware testing, TTL logs real-time battery discharging and charging curves—including temperature profiles and time-to-charge metrics—across on-screen, background, and locked-screen states.

---

## Key Features

### Battery Discharging & Charging Tests
* **Dual Test Modes:** Switch between **Discharging** and **Charging** tests from a single, clean interface.
* **Live Telemetry Cards:** Displays real-time **Battery %**, **Temperature (°C)**, and **Charging State**, with automatic charger plug/unplug warnings.
* **Configurable Stop Thresholds:** Automatically end tests at a target battery percentage (e.g., stop discharging at `20%` or stop charging at `80%` / `100%`).
* **Charging & Thermal Analytics:** Calculates total elapsed time for percentage gained or dropped alongside **Average** and **Peak Battery Temperature (°C)**.

### Flexible & Reliable Sampling Engine
* **Custom Time Intervals:** Schedule samples in **Seconds**, **Minutes**, or **Hours**.
* **Percentage-Change Sampling:** Log samples automatically on every user-defined **% Drop** (Discharging) or **% Gain** (Charging).
* **Screen-Off & Background Logging:** Uses an Android Foreground Service combined with Doze-resistant `AlarmManager.setAlarmClock()` scheduling and fixed-grid timestamp anchoring to minimize missed samples and timer drift while locked.
* **Sample Beep Feedback:** Optional **Beep on sample** toggle plays a short tone each time a data point is logged, even with the screen off.

### History, Reporting & Liquid Glass UI
* **Multi-Format Exports:** Export full timestamped logs (`Time`, `Battery %`, `Temp °C`, `Charging State`) and test summaries to **Excel**, **CSV**, and **PDF**.
* **Test History:** Review saved Charging and Discharging runs or clear previous datasets with one tap.
* **Liquid Glass Design:** Translucent frosted surfaces, subtle specular highlights, and high-contrast typography optimized for both **Dark Mode** and **Light Mode**.

---

## App Navigation

| Tab | Description |
| :--- | :--- |
| **Run** | Launch and monitor primary diagnostic workflows |
| **Battery** | Configure and run live Discharging & Charging tests |
| **History** | Browse saved test sessions and historical logs |
| **Report** | Inspect analytics and export data (Excel, CSV, PDF) |
| **Settings** | Manage appearance, theme mode, and app preferences |

---

## Permissions & Device Setup

For uninterrupted locked-screen logging, TTL uses the following Android permissions:

* `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_SPECIAL_USE` — keeps active logging alive in the background.
* `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` — triggers fixed-grid sample wakeups during Android Doze Mode.
* `WAKE_LOCK` — ensures sensor reads and storage writes complete before the CPU sleeps.
* `POST_NOTIFICATIONS` — shows live sample progress on the lock screen.
* `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` — prevents aggressive OS power managers from pausing active tests.

### Recommended Device Settings
1. Set TTL's **App Battery Usage** to **Unrestricted**.
2. Allow **Alarms & reminders** and **Notifications** when prompted.
3. On devices with built-in power managers (such as Battery Lab or Phone Master), enable **Auto-start** for TTL and lock the app card in **Recent Apps** during long tests.

---

## Getting Started

1. **Clone the repository:**
   ```bash
   git clone [https://github.com/eaniksarker/TTL.git](https://github.com/eaniksarker/TTL.git)
   cd TTL

### Open in Android Studio:
Open the cloned TTL directory in Android Studio and let Gradle sync.

Build & Run:
Connect an Android device with USB debugging enabled (or start an emulator) and run the app.

Issues & Feedback
Found a bug or want to request a feature? Open an issue at github.com/eaniksarker/TTL/issues.

Author
Anik Sarker — @eaniksarker
