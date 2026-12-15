# HealthBridge server

This optional single-owner service stores daily snapshots and answers read-only MCP calls. A phone pushes new summaries over HTTPS. The server never needs a connection to the watch, the phone or a development computer to answer a query about synced dates.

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
| `HB_LISTEN` | Loopback address. Defaults to `127.0.0.1:8787`. |
| `HB_DATA_DIR` | Private directory for `healthbridge.sqlite`. Defaults to `data`. |
| `HB_DATA_KEY` | Exactly 32 random bytes encoded as standard Base64. Keep this key separate from backups. |
| `HB_UPLOAD_TOKEN` | Unique random bearer secret for the phone. Use at least 32 characters. |
| `HB_READ_TOKEN` | Separate random bearer secret for a trusted read client. Omit when using OAuth alone. |

The service binds only to loopback. For remote access put a TLS reverse proxy in front of it and forward the original request path and authorization header. Avoid logging request bodies, full query strings, credentials or tool responses. Use an owner-only secret store or protected environment file outside the repository.

- `PUT /v1/days` accepts a single validated snapshot with the upload credential.
- `POST /mcp` accepts Streamable HTTP with a read credential. A phone upload token has no read access.
- `GET /healthz` returns a status code without reporting data, user details or counts.

Each snapshot is encrypted with AES-256-GCM. The source package, reporting zone, date and revision stay visible as the SQLite index. Back up the data directory and key separately. Losing the key prevents recovery. Newer snapshots replace earlier ones for the same source, zone and date. An older retry cannot overwrite newer data.

### External OAuth

An existing authorization server can handle sign-in. Set all of `HB_RESOURCE` (the exact public HTTPS URL ending in `/mcp`), `HB_ISSUER`, `HB_INTROSPECTION_URL`, `HB_CLIENT_ID`, `HB_CLIENT_SECRET` and `HB_OWNER_SUBJECT`. Serve the protected resource metadata paths through the TLS proxy as well.

The introspection response must identify the owner, bind the token to the resource audience, carry a future expiration and grant `health:read`. If an issuer is included, it must match. The service refuses redirected introspection requests. An independently configured static read token remains valid alongside OAuth.

## Connect a phone

Choose **HealthBridge → Settings → Optional server sync**. Check the source and first date, enter the HTTPS origin without a path and provide the upload credential. Verify the local summary fields first. Enable sync and use **Sync now** for the first import.

With background read access, WorkManager schedules sync approximately every six hours while connected and the battery is sufficient. Each run revisits the latest three days. Use **Refresh from first date** for older corrections. Earlier dates can require history permission. Turning sync off does not remove existing server records.

## Read a report

Start with `list_metrics`. It returns observed keys, checked keys, source packages, zones and date coverage. Use the exact source and time zone when calling the other tools.

| Tool | Parameters | Result |
| --- | --- | --- |
| `read_daily_metric` | `source`, `zone`, `metric`, `from`, `through` | Up to 31 inclusive dates with a status and any recorded values |
| `compare_periods` | `source`, `zone`, `metric`, `from_a`, `through_a`, `from_b`, `through_b` | Two periods up to 366 days each with coverage and partial-day counts |

Use `YYYY-MM-DD` dates. A date can be `observed`, `no_records`, `not_checked` or `not_synced`. Only an observed zero means zero. Server sessions belong to the day they started. For overnight sleep, include the preceding evening. Daily stage lengths are milliseconds. Comparisons report stage time and elapsed session time separately in seconds.

## Cross-device test

With the Android debug app and test package installed on one USB device, run this from the server directory.

```sh
HB_TEST_ADB="$ANDROID_HOME/platform-tools/adb" go test -race -count=1 -run TestAndroidRoundTrip .
```

The fixture uses an in-memory Health Connect double, an isolated SQLite store, temporary tokens and two ephemeral USB mappings. It sends a fictional record through the actual phone uploader and verifies the result against both MCP servers. No real permissions, phone sync settings or health records are used.
