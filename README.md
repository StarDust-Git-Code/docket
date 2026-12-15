# Docket setup guide

Docket is a native Android agenda with a resizable launcher widget, chat-assisted
task capture, and an npm-compatible SDK for separately authorized tools. It keeps
the original Android package and Taskdeck SDK so existing local data and API
clients carry forward.

## 1. Install and use the Android app

Install `Docket-debug.apk` from an Android file manager or with
`adb install Docket-debug.apk`. It supports Android 8.0 (API 26) onward and
targets Android 15 (API 35). The package is `app.taskdeck.agenda.debug`.
This test build uses a local debug certificate. Android requires uninstalling an
existing build signed with a different certificate before installing this one.
Uninstalling clears that install's local data.

- **Today** works locally. Add, edit, complete, or reopen tasks. Incomplete
  tasks are grouped under Overdue, Today, Upcoming, and No date. Open **Show
  completed** to see completed work. The last completion change in the app can
  be undone.
- In **Settings**, enter your API's HTTPS origin and Android token to connect
  chat and sync. Use **Add home-screen widget** or touch and hold the launcher
  home screen and choose **Widgets → Docket**. Resize with the launcher handles.
  Tap a title to open the task, the check to complete it, or the refresh button
  to request sync. The option to hide titles on the widget leaves deadline labels
  visible. In Settings, choose Ink or Cream, or turn on an opaque widget
  background. The glass look uses a translucent tint. Launcher sizing depends
  on Android. The app uses the device font and follows Android’s animator
  duration setting.
- In **Capture**, enter a request such as “Review the S-POD PCB tomorrow at 6 and
  add a task to send the enclosure photos.” Answer the time clarification, then
  review or edit the proposal before applying it. Date-only deadlines stay on
  that calendar date. Timed deadlines store an instant and the original IANA
  zone and display in the device's current zone and clock format. Chat supports
  ISO calendar dates, today/tomorrow/yesterday, “in N days”, and full English month
  names with day and year. For other date formats it can ask for an explicit
  calendar date. Docket records deadlines without scheduling notifications.

### Sync and recovery

SQLite stores a private snapshot and pending edits. Manual changes redraw
immediately, including while offline. On reconnect, mutations use persistent
request IDs and task revisions. If the server rejects a queued edit as a
conflict, **Settings → Review queued changes** lets you inspect and discard the
pending edits before making new edits from current server data.

External updates appear after the next successful refresh. Opening the app or
tapping refresh requests a pull. A network-constrained Android job also checks
opportunistically on a roughly two-hour cadence. Android can defer it based on
battery and connection state. The widget continues to show cached tasks while
the server wakes or the device is offline.

Use Setup to rotate the Android token for the same server. To move to another
server, first sync or record any pending local changes, then clear this app's
storage from Android Settings and configure the new origin.

## 2. Configure your own free backend

1. Place this source in a private Git repository. Create a Render Blueprint from
   the repository. The root `render.yaml` requests a Free Node web service and
   configures the build, start command and public `/healthz` endpoint.
2. Set up a Neon Free PostgreSQL database separately. Copy its pooled connection
   string to Render's `DATABASE_URL` secret. Use TLS and prefer
   `sslmode=verify-full` while retaining Neon connection parameters. The start
   command runs a migration before opening the API port. Task data and mutation
   receipts live in PostgreSQL.
3. Generate separate client tokens locally. Each command emits a raw client token
   and a SHA-256 entry. Keep the raw token in trusted client credential storage.
   Put the server hash entries in a JSON array in Render's `TASKDECK_TOKENS`
   secret. Keep the same credential ID when rotating a token so durable requests
   can still be replayed under that ID.

   ```sh
   node api/tools/generate-token.mjs phone android read write chat
   node api/tools/generate-token.mjs assistant external write
   ```

   Give an external token `read` only if it needs to list tasks. Credentials on
   one service share the same agenda according to scope. Use one service and
   database per private agenda.
4. Set `GEMINI_API_KEY` and `GEMINI_MODEL` in Render to enable chat. Choose an
   available model that supports structured output. Check free-tier availability
   for your account and region and leave paid billing disabled to keep provider
   costs at zero. The API and manual agenda work without a chat provider. Chat
   sends the request and up to 100 existing task titles, deadlines and completion
   flags to the configured provider so it can propose updates. Task notes are
   excluded from that context. The model proposes changes, the API validates
   them, and a separate authorized request applies them.
5. Deploy your Blueprint and enter the Render HTTPS origin in the app. Render
   Free web services can sleep after 15 minutes of inactivity and take around
   a minute to resume. Render Free PostgreSQL expires after 30 days, so the
   Blueprint leaves database provisioning to Neon. Check free quotas on each
   provider. Docket does not schedule any keep-alives.

References are [Render Free](https://render.com/docs/free),
[Neon pricing](https://neon.com/pricing),
[Neon connection pooling](https://neon.com/docs/connect/connection-pooling)
and [Gemini structured output](https://ai.google.dev/gemini-api/docs/structured-output).

To check that the API process is up after deployment, open `/healthz` on its HTTPS origin. A successful health response does not verify database access or Android sync.

## 3. Install the npm SDK in your authorized integration

```sh
npm ci
npm pack --workspace sdk
# From the trusted integration project
npm install /path/to/taskdeck-sdk-0.1.0.tgz
```

See [SDK usage and add/update examples](sdk/README.md). The integration owns its
HTTPS origin, scoped credential, and tool-call authorization. Store stable task
and request UUIDs so a retried tool call stays idempotent. Installing the package
alone does not connect a particular Dot or grant an assistant access.

| Method | Path | Scope |
| --- | --- | --- |
| GET | `/healthz` | Public health response |
| GET | `/v1/tasks` | `read` |
| POST | `/v1/mutations` | `write` and a UUID `Idempotency-Key` |
| POST | `/v1/chat/draft` | `read` and `chat` |

## 4. Build and verify

The API and SDK require Node.js 22 or later. Use a fresh test-only PostgreSQL
database for the integration suite.

```sh
npm ci
npm run build
npm test
TASKDECK_TEST_DATABASE_URL=postgres://localhost/taskdeck_disposable npm test
```

Build Android with Android Studio or Gradle 8.11.1, JDK 17 or 21, and SDK
Platform 35.

```sh
./android/gradlew -p android :app:assembleDebug
```

If the Android Gradle plugin cannot be downloaded, use the included Linux fallback.
It builds the same native source with Platform 35, Build Tools 35.0.0, and the
Kotlin compiler in Gradle 8.11.1.

```sh
ANDROID_HOME=/path/to/android-sdk \
TASKDECK_GRADLE_HOME=/path/to/gradle-8.11.1 \
bash android/tools/build-debug.sh
```

The fallback uses `javac` for generated Android resources. On a JRE-only
machine set `TASKDECK_ECJ_JAR` to Eclipse ECJ 3.40.0. Output is
`android/build/manual/taskdeck-debug.apk`. Keep the local debug signing key
privately if you need to upgrade an existing test installation.

The debug APK accepts `http://127.0.0.1:<port>` only for a local fixture via
`adb reverse`. A release build requires HTTPS. The fixture entry point
`api/test/device-fixture.mjs` uses a deterministic LLM adapter and real
PostgreSQL storage. It binds to loopback and requires
`TASKDECK_TEST_DATABASE_URL` and fixture `TASKDECK_TOKENS`.

For restyling, start with the Android color and theme resources, widget XML,
and the UI helpers in `AgendaActivity.kt`.

An opt-in FCM delivery path could ask Android to pull newer data after an API
write. It would require device registration, revocation, and delivery tests on
the target launcher. The current app uses manual and Android-scheduled sync.
