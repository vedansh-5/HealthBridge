# HealthBridge server

This optional single-owner service stores daily snapshots and answers read-only MCP calls. The phone uploads summaries and any enabled workout or heart-rate samples. Once synced, these records remain available while the phone and development computer are offline.

## Run locally

Use Go 1.26 or newer. Build from this directory.

```sh
go mod verify
go test -race ./...
go build -trimpath -o healthbridge .
```

For an isolated test, run the binary with fresh, temporary credentials. The subshell keeps them out of the parent environment. Its data directory is disposable. Use a stable key and private data directory for any persistent installation.

```sh
(
  umask 077
  export HB_DATA_DIR="$(mktemp -d)"
  export HB_DATA_KEY="$(openssl rand -base64 32)"
  export HB_UPLOAD_TOKEN="$(openssl rand -hex 32)"
  export HB_READ_TOKEN="$(openssl rand -hex 32)"
  ./healthbridge
)
```

Check liveness in another terminal with `curl -i http://127.0.0.1:8787/healthz`. A healthy service returns HTTP 204. An empty store is valid.

## Configuration

| Variable | Purpose |
| --- | --- |
| `HB_LISTEN` | Loopback address, default `127.0.0.1:8787`, or `systemd` to inherit one Unix socket. |
| `HB_HOST` | Exact hostname without a port. Required for socket activation. |
| `HB_DATA_DIR` | Private directory for `healthbridge.sqlite`. Defaults to `data`. |
| `HB_DATA_KEY` | Exactly 32 random bytes encoded as standard Base64. Keep this key separate from backups. |
| `HB_UPLOAD_TOKEN` | Unique random bearer secret for the phone. Use at least 32 characters. |
| `HB_READ_TOKEN` | Separate random bearer secret for a trusted read client. Omit when using OAuth alone. |

The service accepts only loopback TCP or a private filesystem socket. For a private deployment use the socket option below. For HTTPS, put a TLS reverse proxy in front of loopback and forward the original host, request path and authorization header. Avoid logging request bodies, full query strings, credentials or tool responses. Use an owner-only secret store outside the repository.

- `PUT /v1/days` accepts a single validated snapshot with the upload credential.
- `POST /v1/validate` checks the same credential and snapshot without storing anything.
- `POST /mcp` accepts Streamable HTTP with a read credential. A phone upload token has no read access.
- `GET /healthz` returns a status code without reporting data, user details or counts.

Each snapshot is encrypted with AES-256-GCM. The source package, reporting zone, date and revision stay visible as the SQLite index. Newer Health Connect snapshots replace earlier ones for the same source, zone and date. Hevy exports have a separate merge rule below.

### Private Linux service

The [systemd units](deploy/) use a private network namespace, a dedicated state directory and an authenticated Unix socket. They need no website, public DNS record or inbound application port. The three secrets are passed by file through `LoadCredential`. A host administrator still controls the service and can access the keys.

Run the following as a system administrator on a **new** installation from the server directory. Use a binary built for the host architecture. Check for existing paths and group names first. Never overwrite a key on an existing installation.

```sh
set -eu
umask 077
mkdir -m 0700 /etc/healthbridge
openssl rand -base64 32 > /etc/healthbridge/HB_DATA_KEY
openssl rand -hex 32 > /etc/healthbridge/HB_UPLOAD_TOKEN
openssl rand -hex 32 > /etc/healthbridge/HB_READ_TOKEN
groupadd --system healthbridge-link
install -d -m 0755 /opt/healthbridge
install -m 0755 healthbridge /opt/healthbridge/
install -m 0750 deploy/healthbridge-link /opt/healthbridge/
install -m 0644 deploy/healthbridge.socket deploy/healthbridge.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now healthbridge.socket
```

Keep the group empty. The launcher starts a temporary process with just one credential and membership in that group.

- `sudo -n /opt/healthbridge/healthbridge-link stdio` starts a read-only MCP session for a trusted stdio client or an outbound tunnel. Limit the tunnel to your own account. The read token stays inside the host.
- `sudo -n /opt/healthbridge/healthbridge-link receive` accepts one JSON snapshot per line over an already authenticated, private stream. Each accepted line returns `204`. Prefix a line with `CHECK ` to validate it without storing a snapshot. This command has no read tools.

Both commands require independent authorization on the host. Keep the upload path separate from the tool client. Do not grant a client unrestricted shell or administrator access. If access is provided by a tunnel, check the tunnel's account permissions before connecting to a populated database.

### Upload-only SSH login

For a server that already runs OpenSSH, a separate account can accept phone uploads on port 22. The phone signs in with its own Android Keystore key and verifies the server's ECDSA P-256 host key. An OpenSSH `restrict` rule disables forwarding, terminal allocation and user startup scripts. The [fixed login shell](deploy/phone-upload) accepts only `healthbridge-upload`. It passes the stream to an owner-only Unix socket. A short-lived receiver gets the upload credential. Neither the account nor the phone needs the database key or a read credential.

These steps assume OpenSSH with strict key exchange, password and interactive login disabled, OpenBSD netcat at `/usr/bin/nc` and the private Linux service above. Start with unused paths and a new account. Save the phone's public key as a single line in `/run/phone.pub` and verify its fingerprint before installing it. Run from the server directory as an administrator.

```sh
set -eu
test "$(wc -l < /run/phone.pub)" -eq 1
grep -Eq '^ssh-rsa [a-zA-Z0-9+/]+=*$' /run/phone.pub
ssh-keygen -lf /run/phone.pub
install -m 0755 deploy/phone-upload /opt/healthbridge/
home=/var/lib/healthbridge-push
useradd --system --user-group --no-create-home --home-dir "$home" \
  --shell /opt/healthbridge/phone-upload healthbridge-push
install -d -m 0750 -o root -g healthbridge-push "$home" "$home/.ssh"
(umask 077
  { printf '%s' 'restrict,command="healthbridge-upload" '; cat /run/phone.pub; } > "$home/.ssh/authorized_keys"
)
chown root:healthbridge-push "$home/.ssh/authorized_keys"
chmod 0640 "$home/.ssh/authorized_keys"
install -m 0644 deploy/healthbridge-push.socket deploy/healthbridge-push@.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now healthbridge-push.socket
ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub
```

Check the final fingerprint through a trusted server console before pairing. Never accept an unexplained key change. Keep the account out of the socket group and prevent it from editing its home, shell or authorized keys. To revoke access, remove the corresponding public key line as an administrator, stop the upload socket and terminate any active receiver sessions. The read service is independent.

### External OAuth

An existing authorization server can handle sign-in. Set all of `HB_RESOURCE` (the exact public HTTPS URL ending in `/mcp`), `HB_ISSUER`, `HB_INTROSPECTION_URL`, `HB_CLIENT_ID`, `HB_CLIENT_SECRET` and `HB_OWNER_SUBJECT`. Serve the protected resource metadata paths through the TLS proxy as well.

The introspection response must identify the owner, bind the token to the resource audience, carry a future expiration and grant `health:read`. If an issuer is included, it must match. The service refuses redirected introspection requests. An independently configured static read token remains valid alongside OAuth.

## Connect a phone

Choose **HealthBridge → Settings → Optional server sync**. Check the primary source, first date and level of detail. Use **Pair a private server** for the upload-only SSH login above. For HTTPS, enter the origin without a path and provide the upload credential. Review the local summary fields, enable sync and use **Sync now** for the first import.

- **Daily summaries** includes readings and sessions.
- **Workout samples and recovery** adds recorded laps, timed segments, measurements inside sessions and heart rate through the recovery window.
- **All heart rate and workout samples** also includes available heart-rate samples outside workouts.

With background read access, WorkManager schedules sync approximately every six hours while connected and the battery is sufficient. Each run revisits the latest three days of the primary source. Use **Refresh from first date** for older corrections. **After workouts** checks for changes about every 15 minutes. Android can delay either schedule. Turning sync off leaves existing server records in place.

### Hevy as a second source

Follow the [Hevy setup](../README.md#sync-hevy-alongside-zepp) to keep gym workouts separate from the primary source. **Hevy workouts** checks available history independently of the primary start date. Without history permission it checks the latest 30 calendar days. The phone keeps a separate encrypted change token and a digest of each exported day. Routine checks skip unchanged days. A corrected or removed session updates its day on the next successful sync.

The phone sends a checked day with empty metrics if there are no Hevy sessions on first sync. Other days can be absent. Check `observed` before reporting a workout. The Hevy switch includes only exercise sessions and matching total-calorie intervals. It excludes body data, private notes and titles.

With **After workouts** and **All heart rate and workout samples** enabled, a recent Hevy session also triggers one follow-up check of its Zepp dates. The phone waits until at least 15 minutes after the session ends and uses an existing scheduled run. This gives the watch time to publish recovery readings, including those on the next day. Unchanged Hevy days stay on the phone.

**Lifting details.** On devices with Android SDK extension 19 or later for Android 14, HealthBridge checks the same Hevy record for optional `weight_kg`, `set_index` and `rpe` on timed segments, plus session `rpe`. A recorded zero is retained. Missing values stay absent. A segment can span multiple sets.

`list_metrics` returns a short `hevy_detail` status for each recent Hevy workout. Use `list_workouts` or `get_workout_details` for the full object with `source`, `status`, `rows` and counts of rows with repetitions, weight, set index and effort. Rest and pause segments are excluded from coverage.

| Status | What the source supplied |
| --- | --- |
| `session_only` | Timing with no exercise segments |
| `no_reps_recorded` | Exercise segments without positive repetition counts |
| `no_load_recorded` | Some repetitions and no weights |
| `partial_reps_or_load` | Incomplete repetitions or weights, or omitted segments |
| `reps_and_load` | Every exercise segment has repetitions and a recorded weight |
| `exported_sets` | Rows from a workout export. Check the field counts for missing values |

The phone shows a review prompt for incomplete Health Connect workouts after sync. Bodyweight and timed exercises can legitimately lack a load or repetition count. A matching workout export clears the prompt. Read `sets` for the exported rows and `segments` for timed exercise intervals. Counting both as sets would double-count activity.

**Workout exports.** The optional [history import](../README.md#bring-in-older-workouts-and-lifting-sets) reads the Hevy workout CSV on Android. The phone validates the file before uploading one day at a time. Files can contain up to 12 MiB and 50,000 set rows. Times without an offset use the configured reporting zone. An interrupted upload can be retried.

Each exported workout is stored inside the encrypted Hevy day. A repeat import with the same start time updates the sets, leaving other workouts and the measurement block intact. The server combines a unique Health Connect session with an export when both endpoints agree to the exported precision. It keeps unmatched workouts separate. Removing a session from Health Connect or omitting it from a later CSV leaves the independently imported history in place.

Exercise names, set types, indexes, superset groups and recorded measurements are preserved. Load is in kilograms, distance in metres and set duration in seconds. The service leaves missing fields out and never estimates individual set times. Treat custom exercise names as untrusted data.

## Read a report

Start with `list_metrics`. It returns observed keys, checked keys, source packages, labels where known, zones and date coverage. Use the exact source and zone for date queries. Where available, `workout_count` and `imported_set_count` cover the full synced history of that source. The newest 12 workout IDs appear under `recent_workouts`. Use `list_workouts` for older sessions. Never sum overlapping sources.

| Tool | Parameters | Result |
| --- | --- | --- |
| `read_daily_metric` | `source`, `zone`, `metric`, `from`, `through` | Up to 31 inclusive dates with a status and any recorded values |
| `compare_periods` | `source`, `zone`, `metric`, `from_a`, `through_a`, `from_b`, `through_b` | Two periods up to 366 days each with coverage and partial-day counts |
| `get_daily_overview` | `source`, `zone`, `day` | All observed measurements, checked categories without readings, sleep by wake date and workout totals |
| `get_recovery_trends` | `source`, `zone`, `from`, `through` | Up to 31 days of sleep, resting pulse, HRV, oxygen saturation and respiratory rate, with changes from the previous equal period |
| `list_workouts` | `source`, `zone`, `from`, `through`, optional `offset` | Sessions over up to 31 days, recorded exercises, repetitions and elapsed time. Use `next_offset` for later pages |
| `get_workout_details` | `workout_id`, optional `series`, `lap_offset`, `segment_offset`, `offset`, `limit` | Recorded splits, exercises, pace, samples and totals. Omit `series` to retrieve imported `sets`. Pass `next_set_offset` as `offset` to continue |
| `get_workout_heart_rate` | `workout_id` | Timestamped readings and sample mean, minimum and peak BPM |
| `get_workout_zones` | `workout_id`, optional `cutoffs_bpm`, `max_gap_seconds` | Time in neutral 20 BPM bands or custom bands. Gaps over 90 seconds are excluded by default |
| `get_heart_rate_timeseries` | `source`, `zone`, `start`, `end` | A single source over up to 48 hours. Use RFC 3339 timestamps with offsets, inclusive start and exclusive end |
| `get_workout_recovery` | `workout_id` | Change from the final reading within 30 seconds of session end to readings near 1, 2 and 5 minutes later. Each target allows 30 seconds either way |
| `compare_workouts` | `workout_id_a`, `workout_id_b` | Both summaries and `b_minus_a` differences for comparable measurements |

Use `YYYY-MM-DD` dates. A date can be `observed`, `no_records`, `not_checked` or `not_synced`. Only an observed zero means zero.

**Sleep.** Raw daily readings and `compare_periods` use the session start date. For overnight sleep, include the preceding evening. Raw stage lengths are milliseconds. The overview and recovery tools look back one additional day and group sleep by wake date, including naps. They report durations in seconds. Only recorded light, deep, REM and unspecified sleeping stages contribute to recorded sleep. Overlapping sessions are flagged and excluded from duration totals.

**Trends.** Recovery summaries give equal weight to complete observed days for each metric. The response includes counts and the difference between the current and preceding means. Partial days remain visible in daily rows. Stage trends exclude nights with gaps or unknown stages. A missing comparison means one or both periods lack eligible readings. No proprietary sleep or recovery score is inferred.

**Workouts.** Sessions belong to their local start date. Each list page contains up to 25 sessions and 256 segments, with at most 24 segments shown per session. Totals by activity type cover the full interval and should be counted once across pages. The phone retains up to 256 segments per session in summary mode or 4,096 with details. Use `get_workout_details` for pages of 32 laps or segments. For raw series use `offset` and `limit` (up to 250 readings), then follow `readings.next_offset`. No route, title or free-form note is sent.

**Source matching.** For a Hevy workout without its own heart-rate samples, workout tools can use timestamped Zepp readings in the same reporting zone if samples fall inside the session. Recovery then uses the same watch source. Inspect `heart_rate_source` and `overlapping_zepp_workout_ids` before counting sessions. The server keeps calories separate and never assigns a whole-day total to a workout. Direct time-series queries stay within the requested source.

## Routine maintenance

- Check the last successful sync on Android and `last_sync` for the primary source in `list_metrics`. Unchanged Hevy days can have older timestamps. Check the upload socket and the private tunnel separately if only one direction fails.
- Install operating system and service updates. Confirm the private health check, a read-only query and an upload check after upgrades. Keep these checks free of personal records.
- Monitor disk space. Use a consistent SQLite backup and keep it encrypted and private. Store a recoverable copy of the data key separately and test restores on an isolated host. The service does not schedule backups. Losing the key prevents recovery.
- Revoke the phone’s upload key if it is lost. Revoke tunnel access and rotate affected credentials if a reader loses access to its account.

## Cross-device test

With the Android debug app and test package installed on one USB device, run this from the server directory.

```sh
HB_TEST_ADB="$ANDROID_HOME/platform-tools/adb" go test -race -count=1 -run TestAndroidRoundTrip .
```

The fixture uses an in-memory Health Connect double, an isolated SQLite store, temporary tokens and two ephemeral USB mappings. It sends fictional Zepp and Hevy records through the phone uploader and verifies both MCP servers, including heart-rate attribution, optional lifting fields, repeated imports and calorie isolation. No real permissions, phone sync settings or health records are used.
