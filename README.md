<h1 align="center">
  <img src="docs/healthbridge-cover.svg" width="100%" alt="HealthBridge — Health Connect to MCP on Android">
</h1>

<p align="center">
  <strong>Review your health data on Android or query it privately from an MCP client.</strong><br>
  Read-only access to Health Connect · Android 14+ · Kotlin and Go
</p>

<p align="center">
  <a href="#first-report">First report</a> &nbsp;·&nbsp;
  <a href="#mcp-access">MCP tools</a> &nbsp;·&nbsp;
  <a href="#sync-hevy-alongside-zepp">Hevy</a> &nbsp;·&nbsp;
  <a href="#privacy">Privacy</a> &nbsp;·&nbsp;
  <a href="#development">Build</a> &nbsp;·&nbsp;
  <a href="server/README.md">Server setup</a>
</p>

HealthBridge turns readings from apps such as **Zepp** and **Hevy** into reports you can check on your phone. Choose a source, dates and [measurements](#what-you-can-read). For access across devices, sync selected records to a server you control. Your development computer can stay off.

| What would you like to do? | Start here |
| --- | --- |
| Review last night’s sleep or compare two weeks | [Create a local report](#first-report) without an account |
| Keep one document current | [Link a report file](#keep-one-report-up-to-date) |
| Ask about trends, heart-rate zones or workout recovery | [Connect a private server](#mcp-access) |
| Look up exercises, sets, weights and reps | [Sync Hevy](#sync-hevy-alongside-zepp) or [bring in a workout export](#bring-in-older-workouts-and-lifting-sets) |

## First report

<p align="center">
  <img src="docs/report-form.webp" width="36%" alt="Dark theme showing a Zepp report, date selection and comparison switch">
  &nbsp;&nbsp;
  <img src="docs/sample-report.webp" width="36%" alt="Light theme showing a fictional activity report ready for review">
</p>
<p align="center"><em>Choose a source and dates, then review the report before sharing. The readings shown are fictional.</em></p>

1. Let your tracker’s companion app finish syncing to [Health Connect](https://developer.android.com/health-and-fitness/guides/health-connect). For an Amazfit watch, use Zepp.
2. Open **HealthBridge → Data source → Choose read permissions**. Grant only the categories you want to use.
3. Choose one source from the 30-day scan. Pick a preset such as **Sleep**, **Activity** or **Workouts**, or select individual metrics.
4. Choose up to 31 days. **Compare periods** adds the preceding interval of the same length.
5. Tap **Preview report**. Copy the result into a conversation or share it with another app when you’re ready.

For quicker access, add the Quick Settings tile. In supported text editors, select a question and choose **HealthBridge** to review and insert the result.

### Keep one report up to date

<details>
<summary>Link a single rolling text file to a document reader</summary>

1. Preview a report ending today or yesterday. Open **⋮ → Link a report file** and check the source, dates and measurements.
2. Create **HealthBridge.txt** with the Android file picker. Choose local storage or a private folder in a provider such as Google Drive. HealthBridge requests write access to this file only.
3. In **Settings → Linked report**, use **Refresh now** or allow background reads for updates roughly every six hours. Each update keeps the same source, time zone, range length and observed metrics. Your question stays out of the file.
4. Open the file from a connected client and check the date inside. If no new readings are available, the previous report remains in place. A cloud provider may take time to upload changes.

The file is plain text. Anyone with access to it can read the report, and the provider may retain older versions. **Unlink file** stops updates and releases access. Delete the file separately if needed.

</details>

## How it works

![Zepp and Hevy send data to Health Connect. HealthBridge reads it on Android, accepts an optional Hevy export and can upload selected data to a private server for read-only MCP queries.](docs/data-flow.svg)

A local report uses **one source at a time**. If two apps both recorded the same walk, choose the one you want to count. The optional Go service keeps each source separate and can match a Hevy session with Zepp heart-rate samples by time.

## What you can read

| Area | Examples |
| --- | --- |
| Sleep | Session times, time recorded asleep, light, deep, REM and awake stages |
| Recovery | Resting heart rate, heart rate variability (RMSSD), respiratory rate and oxygen saturation |
| Activity | Steps, distance, elevation, active energy and total energy |
| Workouts | Session type, elapsed time, recorded exercises, repetitions, lap counts, speed and power summaries |
| Body | Weight, height, fat percentage, lean mass and body water |
| Other readings | Heart rate, VO₂ max, blood pressure, temperature, glucose and nutrition |

**Availability depends on the source, dates and permissions.** The source scan shows what each app actually wrote. Missing readings stay empty. Local sleep reports use the wake date and show time recorded asleep separately from elapsed time. Daily averages show how many days had readings.

## MCP access

Both modes use the [Model Context Protocol](https://modelcontextprotocol.io/) with read-only tools. Choose the one that fits where your client runs.

| | On this phone | On a private server |
| --- | --- | --- |
| Data | One reviewed report | Synced history and optional timestamped readings |
| Start | **Review report → ⋮ → Local MCP access** | [Set up the service](server/README.md) and enable **Optional server sync** |
| Connection | Streamable HTTP on loopback with a new bearer token | Private stdio tunnel or HTTPS with a read token or OAuth |
| Availability | While the session is visible, up to ten minutes | Last successful upload, even while the phone is offline |
| Tools | `list_metrics`, `read_daily_metric`, `get_report` | [12 read-only tools](server/README.md#read-a-report) |

For a phone session, keep HealthBridge visible in split screen. The port and token change each time. Stopping the session or leaving the screen closes it. The question you typed stays out of tool responses.

Cloud clients cannot reach the phone’s loopback address. The [private Linux service](server/README.md#private-linux-service) can use a tunnel without a public web endpoint. Clients without MCP support can use a reviewed report or a linked file.

### Questions to try

| Ask your connected client | Server tools |
| --- | --- |
| Which sources and measurements are available? | `list_metrics` |
| What was recorded yesterday? What was missing? | `get_daily_overview`, `read_daily_metric` |
| How did sleep, resting pulse and HRV change over two weeks? | `get_recovery_trends`, `compare_periods` |
| Which gym sessions include individual sets and weights? | `list_workouts`, `get_workout_details` |
| What was my peak heart rate and how much time fell in each band? | `get_workout_heart_rate`, `get_workout_zones` |
| How did my pulse change 1, 2 and 5 minutes after stopping? | `get_workout_recovery`, `get_heart_rate_timeseries` |
| How did my last two runs compare for pace, splits and effort? | `compare_workouts` |

Start with `list_metrics`. Use its source and time zone for date queries, or pass a returned `workout_id` to a workout tool. A category under `checked` alone has no observed records. Heart-rate zones use 20 BPM bands by default and accept custom cutoffs. Missing samples leave gaps, and daily averages never stand in for a workout.

### Sync Hevy alongside Zepp

**Hevy Free works through Health Connect and workout exports.** No separate developer key is needed. Use version 0.9.0 or newer on both sides for lifting detail checks. Upgrade the server first.

1. In Hevy, open **Profile → Settings → Integrations → Health Connect**. Allow exercise and optionally total calories. When saving a workout, check [**Sync with → Health Connect**](https://help.hevyapp.com/hc/en-us/articles/34204824335255-How-to-Connect-Hevy-to-Google-Fit-Using-Health-Connect).
2. In **HealthBridge → Settings → Optional server sync**, configure Zepp. Turn on **Hevy workouts** to check accessible sessions immediately. Use **Sync now** at any time.
3. For watch readings during Hevy-only sessions, choose **All heart rate and workout samples** for Zepp. Check `heart_rate_source` in the result. If both apps tracked the same session, count it once and choose one calorie estimate.

**When does a workout appear?** After Hevy publishes it, the six-hour sync can pick it up. **After workouts** also checks for changes roughly every 15 minutes. With all heart-rate samples enabled, a session seen just after it ends gets one follow-up check for delayed watch readings. Android can delay scheduled work.

**Are the sets complete?** Look for `hevy_detail` in `list_metrics` or `get_workout_details`. HealthBridge keeps recorded repetitions and reads weight, set index and perceived effort where the phone and source provide them. Timed segments may cover several sets. The app and MCP [flag gaps](server/README.md#hevy-as-a-second-source) without sending notifications. Bodyweight or timed exercises may legitimately have no load or reps.

#### Bring in older workouts and lifting sets

Use an export to bring in older sessions or fill gaps flagged by **Review Hevy history**. Enable server sync and Hevy first.

1. In Hevy open **Profile → Settings → Export & Import Data → Export Data → [Export Workouts](https://help.hevyapp.com/hc/en-us/articles/43708290987415-Exporting-Your-Data-from-Hevy)**.
2. Share the workout CSV directly with **HealthBridge**. For a saved CSV, open **Settings → Optional server sync → Import Hevy history**.
3. Check the dates, time zone and counts. Tap **Import workouts**. The app reads the file on the phone and sends structured records to your configured server. Workout titles, descriptions and notes stay out. Exercise names, including custom names, are shared.
4. Check `workout_count` and `imported_set_count` in Hevy’s `list_metrics` entry. Use a `recent_workouts` ID with `get_workout_details` to see ordered sets, load, repetitions and any recorded effort, distance or duration.

Importing the same file again is safe. A new export can fill in sets that automatic sync misses. The app never writes an imported workout back to Health Connect. If you saved the CSV yourself, the original remains where you saved it.

## Privacy

- Health Connect access is read-only. The app never connects to a watch or changes Bluetooth pairing.
- Reports stay in memory until you choose to share or link a file. Clipboard copies carry Android’s sensitive-content flag. The receiving app can retain shared text.
- Server sync starts off. Choose daily summaries with sessions, add timestamped workout and recovery readings, or also include heart rate outside workouts. GPS routes, session titles and notes stay out. Android Keystore protects the upload credential.
- Hevy workout sync skips body measurements. You can turn it off independently of Zepp. Only share an export after checking its date range and set count.
- The Go service encrypts snapshot contents in SQLite with AES-256-GCM. Source, reporting zone, date and revision remain visible in the index. Give read access only to trusted clients. See [storage and maintenance](server/README.md#routine-maintenance).
- Turning sync off stops further transfers. Copies already sent remain at their destination. Revoke Health Connect access in Android settings at any time.
- Keep exported reports, screenshots of real data, keys and local configuration out of version control.

## Development

Use an Android 14 or newer device, JDK 17 and Android SDK 36 with extension 19. Install the platform with the SDK Manager or the command below. The Gradle wrapper is included.

```sh
sdkmanager "platforms;android-36-ext19" "platform-tools" "build-tools;35.0.0"
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:installDebug
```

To restrict sharing to one installed app, add `-Phealthbridge.sharePackage=com.example.messaging` with its actual Android package name. Without this property, Android shows its system share sheet. For a smaller personal build, use `./gradlew :app:assembleRelease -Phealthbridge.localInstall=true`. This uses the local debug signing identity for in-place updates. Keep the keystore private. Standard release builds are unsigned.

The [device tests](android/app/src/androidTest/java/dev/vedansh/healthbridge) use synthetic records for pagination, source filtering, daylight saving transitions, layout, permissions and local MCP. Run `./gradlew :app:connectedDebugAndroidTest` with a development device. The real source probe and USB integration test require explicit opt-in.

For the optional [Go service](server/README.md#run-locally), use Go 1.26 or newer. The [USB round trip](server/README.md#cross-device-test) exercises phone uploads and both MCP servers with fictional data.
