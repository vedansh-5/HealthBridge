<p align="center">
  <img src="docs/healthbridge.svg" width="74" height="74" alt="">
</p>

<h1 align="center">HealthBridge</h1>

<p align="center">Read your Health Connect data on Android. Review a report or query it with MCP.</p>

<p align="center">
  <a href="#first-report">First report</a> ·
  <a href="#what-you-can-read">Measurements</a> ·
  <a href="#mcp-access">MCP tools</a> ·
  <a href="#sync-hevy-alongside-zepp">Hevy</a> ·
  <a href="#development">Build</a> ·
  <a href="server/README.md">Server setup</a>
</p>

<p align="center">
  <img src="docs/report-form.webp" width="275" alt="Choosing a source, dates and comparison in dark mode">
  &nbsp;
  <img src="docs/sample-report.webp" width="275" alt="Reviewing a fictional activity report in light mode">
</p>

HealthBridge builds each local report from one source so you can choose which device to count when both record a walk. With a private server you can also sync Hevy workouts alongside your watch data. Both modes work with your computer switched off. Local reports need no account.

## First report

1. Let your tracker’s companion app finish syncing to [Health Connect](https://developer.android.com/health-and-fitness/guides/health-connect). For an Amazfit watch, this is Zepp.
2. Open **HealthBridge → Data source → Choose read permissions**. Grant the categories you need. Each app has its own permissions.
3. Pick a source from the 30-day scan. Choose **Sleep**, **Activity**, **Workouts**, another preset or individual metrics.
4. Select up to 31 calendar days. **Compare periods** adds the preceding interval of the same length. The exact dates appear beside the switch.
5. Tap **Preview report**. Review the text, then copy it into an existing conversation or share it with another app.

For faster access, add the Quick Settings tile from **Settings**. In editors that support Android text processing, select an editable question and choose **HealthBridge**. You can review and insert the result before sending it.

### Keep one report up to date

When a client can open documents, you can maintain a single rolling report without setting up a server.

1. Preview a report ending today or yesterday. Open **⋮ → Link a report file** and check the source, dates and measurements.
2. Create **HealthBridge.txt** with the Android file picker. Choose local storage or a private folder in a provider such as Google Drive. HealthBridge requests write access to this file only.
3. In **Settings → Linked report**, use **Refresh now** or allow background reads for updates roughly every six hours. Each update keeps the same source, time zone, range length and observed metrics. Your question stays out of the file.
4. Open the file from a connected client and check the date inside. If no new readings are available, the previous report remains in place. A cloud provider may take time to upload changes.

The file is plain text. Anyone with access to it can read the report, and the provider may retain older versions. **Unlink file** stops updates and releases access. Delete the file separately if needed.

## What you can read

| Area | Examples |
| --- | --- |
| Sleep | Session times, time recorded asleep, light, deep, REM and awake stages |
| Recovery | Resting heart rate, heart rate variability (RMSSD), respiratory rate and oxygen saturation |
| Activity | Steps, distance, elevation, active energy and total energy |
| Workouts | Session type, elapsed time, recorded exercises, repetitions, lap counts, speed and power summaries |
| Body | Weight, height, fat percentage, lean mass and body water |
| Other readings | Heart rate, VO₂ max, blood pressure, temperature, glucose and nutrition |

**Availability depends on the source, dates and permissions.** The source scan shows what each app actually wrote. HealthBridge does not invent sleep scores, infer missing workout sets or turn absent readings into zeroes. Local sleep reports group sessions by wake date and distinguish elapsed time from recorded sleep. Daily averages show coverage when days are missing.

## MCP access

Both modes use the [Model Context Protocol](https://modelcontextprotocol.io/) over Streamable HTTP. All tools are read-only.

| | Phone session | Optional Go server |
| --- | --- | --- |
| Scope | One reviewed report | Daily summaries, optional workout measurements and heart-rate samples |
| Start | **Review report → ⋮ → Local MCP access** | [Configure the service](server/README.md), then enable sync on Android |
| Client | Same-device HTTP client with bearer support | A private stdio client or HTTPS with a read token or OAuth |
| Tools | `list_metrics`, `read_daily_metric`, `get_report` | Discovery, daily readings, comparisons, daily overview, recovery trends and workouts |

The phone listens on a random loopback port and creates a new bearer token each time. Keep the session visible in split screen. It closes after ten minutes, when you stop it or when HealthBridge leaves the screen. Your question stays out of tool responses.

A cloud client cannot reach the phone’s loopback address. The [private Linux service](server/README.md#private-linux-service) supports a stdio tunnel without a public web endpoint. For clients without custom MCP support, use the reviewed text or linked report.

Try these questions after connecting a client to the [server tools](server/README.md#read-a-report).

- Which metrics were recorded in the past month?
- How did my recorded sleep, resting pulse and HRV change between the past two full weeks?
- Which gym sessions have individual exercises and repetitions?
- How did my bench press sets, reps and weights change across my last four Hevy sessions?
- Which parts of my last workout have heart-rate readings, and how much time did I spend in each band?
- What was recorded yesterday, and which readings were missing?

### Sync Hevy alongside Zepp

This uses Health Connect on Android. You can use Hevy Free without a separate API key.

1. In Hevy, open **Profile → Settings → Integrations → Health Connect**. Allow Hevy to write exercise sessions and, if wanted, total calories. When saving a workout, check [**Sync with → Health Connect**](https://help.hevyapp.com/hc/en-us/articles/34204824335255-How-to-Connect-Hevy-to-Google-Fit-Using-Health-Connect).
2. In **HealthBridge → Settings → Optional server sync**, enable your primary Zepp sync. Turn on **Hevy workouts** to check all accessible Hevy sessions immediately. Use **Sync now** to check again, or let the six-hour sync run. **After workouts** also checks for changes roughly every 15 minutes when Android allows.
3. Call `list_metrics` and look for `workouts` under Hevy’s `observed` keys. A key under `checked` alone means the phone checked that category and found no records. Automatic sync can read only what Hevy wrote to Health Connect.

Use `list_workouts` with the Hevy source and pass a returned ID to `get_workout_details`. For a gym session logged only in Hevy, **All heart rate and workout samples** on the Zepp side gives the server access to any matching watch readings. Check `heart_rate_source` for their origin. If both apps recorded the same session, count it once and use one calorie estimate.

#### Bring in older workouts and lifting sets

With server sync and Hevy enabled, you can import history missing from Health Connect. Use a server running version 0.8.0 or later.

1. In Hevy open **Profile → Settings → Export & Import Data → Export Data → [Export Workouts](https://help.hevyapp.com/hc/en-us/articles/43708290987415-Exporting-Your-Data-from-Hevy)**.
2. Share the workout CSV directly with **HealthBridge**. For a saved CSV, open **Settings → Optional server sync → Import Hevy history**.
3. Check the dates, time zone and counts. Tap **Import workouts**. The app reads the file on the phone and sends structured records to your configured server. Workout titles, descriptions and notes stay out. Exercise names, including custom names, are shared.
4. Check `workout_count` and `imported_set_count` in Hevy’s `list_metrics` entry. Use a `recent_workouts` ID with `get_workout_details` to see ordered sets, load, repetitions and any recorded effort, distance or duration.

Importing the same file again is safe. A new export can fill in sets that automatic sync misses. The app never writes an imported workout back to Health Connect. If you saved the CSV yourself, the original remains where you saved it.

## Privacy

- Health Connect access is read-only. The app never connects to a watch or changes Bluetooth pairing.
- Reports stay in memory until you choose to share or link a file. Clipboard copies carry Android’s sensitive-content flag. The receiving app can retain shared text.
- Server sync starts off. Choose daily summaries with sessions, add timestamped workout and recovery readings, or also include heart rate outside workouts. GPS routes, session titles and notes stay out. Android Keystore protects the upload credential.
- The separate Hevy switch includes available sessions, exercises, repetitions, laps and calorie intervals within those sessions. It skips body measurements. You can turn it off while keeping Zepp sync active.
- Turning sync off stops further transfers. Copies already sent remain at their destination. Revoke Health Connect access in Android settings at any time.
- Keep exported reports, screenshots of real data, keys and local configuration out of version control.

## Development

Use Android 14 or newer, JDK 17 and Android SDK 36. The Gradle wrapper is included.

```sh
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:installDebug
```

To restrict sharing to one installed app, add `-Phealthbridge.sharePackage=com.example.messaging` with its actual Android package name. Without this property, Android shows its system share sheet. For a smaller personal build, use `./gradlew :app:assembleRelease -Phealthbridge.localInstall=true`. This uses the local debug signing identity for in-place updates. Keep the keystore private. Standard release builds are unsigned.

The [device tests](android/app/src/androidTest/java/dev/vedansh/healthbridge) use synthetic records for pagination, source filtering, daylight saving transitions, layout, permissions and local MCP. Run `./gradlew :app:connectedDebugAndroidTest` with a development device. The real source probe and USB integration test require explicit opt-in.

The [Go service](server/) has a separate build and test suite. A server is optional for local reports.
