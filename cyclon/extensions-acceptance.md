# Cyclon app compatibility, geofencing and Calendar sync

This round adds per-app troubleshooting, explicit failed callbacks for unsupported
location APIs, app-scoped geofencing, and Google Calendar sync (on by default, download
only, since CYC-2073; it steps aside for the Google Calendar app's own sync where that
app can sync, see [two-way Calendar sync](calendar-two-way.md)). Download-only
mode uses the native account consent flow and the `calendar.readonly` OAuth scope.
An explicit two-way option authorizes the full `calendar` scope and uploads local
event changes only in selected writable calendars. Conflicting changes are held
for an owner choice. Turning sync off cancels scheduling and retains downloaded
data. See [two-way Calendar sync](calendar-two-way.md) for the upload safety design,
Transfer Phone contract, and additional acceptance scenarios.

Calendar sync keeps recurring masters, moved/cancelled exceptions, timezones,
all-day dates and popup reminders in Android's Calendar Provider. Every page is
fetched before pruning or committing a new sync token. Expired tokens trigger a
complete replacement fetch before reconciliation. A removed remote calendar is
hidden while all its local events are retained. Failed requests and unreadable
provider state cannot be interpreted as an empty calendar.
Checkpoints live on the owned Calendar Provider row, so clearing its data forces a
full snapshot. Account removal withdraws its saved opt-in and status. Individual
calendar sync choices are retained, including through removal/restoration; disabled
calendars refresh their metadata without downloading or reconciling events.
Response pages are bounded to 16 MiB, calendar lists to 200 entries, and a single
calendar snapshot to 10,000 events/16 MiB of event data. Exceeding a bound fails
without pruning or committing a new token; exceptionally large calendars need a
staging implementation before those limits can be raised safely.

Geofencing supports circle registration, replacement, removal by IDs or pending
intent, ENTER/EXIT/DWELL, initial triggers, expiration and same-boot process recovery.
Registration requires the owner's fine/background location permission and mutable,
owner-created pending intent. Revoked permission removes registrations. Limits are
100 fences and five pending intents per app, plus 500 fences overall. Requests use
the existing fused manager and share a balanced subscription per owner. Passive GPS
fixes can satisfy that subscription. An uncertain boundary reading may trigger a
short high-accuracy check. The last confirmed state survives ambiguous fixes and
renewals of the same place. A positive dwell delay requires a fresh, confident
reading at or after the deadline. Apps must register again after reboot.

Per-app troubleshooting reads only the owner-selected package and existing recorded
push state. Permission/configuration findings remain separate from real delivery,
position acquisition and sign-in. Recovery opens native settings; opening the page
does not register, reconnect, sign in or request a position. The shared health
report adds Calendar status but still contains only enums and numeric timestamps.

## Repeatable checks

Run host regression tests with the pinned location-source APK:

```sh
./gradlew -Pcyclon.locationSourceApk=/absolute/path/upstream.apk \
  :calendar-sync:test :people-sync:test \
  :play-services-location-core:testDefaultDebugUnitTest \
  :play-services-core:testMapboxDefaultDebugUnitTest
```

For the location harness alone, run the following from the repository root.

```sh
./gradlew -Pcyclon.locationSourceApk=/absolute/path/upstream.apk \
  :play-services-location-core:testDefaultDebugUnitTest \
  :play-services-location-core-provider:testDebugUnitTest
```

`GeofenceDeliveryTest` runs the location service implementation in Robolectric.
It drives synthetic positions and elapsed time, checks the actual broadcast payloads
and recreates the manager from its same-boot cache. The host tests do not exercise
a separate Google SDK client process, real radio power, or Android suspend latency.

Build the Android fixtures:

```sh
./gradlew -Pcyclon.locationSourceApk=/absolute/path/upstream.apk \
  :calendar-sync-android:assembleDebugAndroidTest \
  :play-services-location-core:assembleDefaultDebugAndroidTest
```

Open a dedicated AOSP emulator in T3's Device panel. Keep it offline; do not add a
Google account. Use its exact serial below. The runner refuses physical devices,
checks the reserved fixture package names, refuses to replace installed fixtures,
and retains SHA-256 receipts from both local and installed bytes. It installs and
removes only the two synthetic fixture apps. The Calendar fixture creates/cleans
its own UUID account. The location fixture uses only a synthetic GPS provider and
removes it after testing. No product app is reinstalled by this runner.

```sh
python3 cyclon/run-extension-fixtures.py --serial emulator-5558 \
  --calendar-apk calendar-sync-android/build/outputs/apk/androidTest/debug/calendar-sync-android-debug-androidTest.apk \
  --location-apk play-services-location/core/build/outputs/apk/androidTest/default/debug/play-services-location-core-default-debug-androidTest.apk \
  --aapt /absolute/path/android-sdk/build-tools/35.0.0/aapt \
  --output /absolute/path/outside-git/extension-fixtures
```

The Android tests exercise Calendar Provider recurrence expansion, cancelled
exceptions, idempotency, dirty/unowned row protections, opt-out, and calendar
removal/restoration. They also exercise the actual location service/Binder API,
pending-intent ENTER/DWELL/EXIT delivery, removal and failed unsupported callbacks.
They cover sampling interval changes without losing registrations, an immediate
successful no-op location flush, provider-reset recovery, account-removal opt-out,
and preservation of per-calendar sync choices.
Host tests cover pagination failures, invalid token recovery, repeated cursors,
consent withdrawal, timezone mapping and transition/health precedence.

## Dedicated signed-device acceptance before OTA

Retain an exact source pin, dedicated-signed APK hash/version, installed-byte
readback, device serial and result receipt for every scenario. Use only a designated
test account and synthetic calendars. The following remain separate from host and
offline emulator evidence:

- A real selected app receives a notification, acquires a position, and completes
  its Google sign-in flow. Repeat network changes, paused push, permission denial,
  disabled/suspended app, and account authorization loss. Troubleshooting must
  report configuration/observations without claiming actual success.
- Calendar authorization succeeds with the readonly scope, and full scope only
  after selecting two-way sync. Verify local create/edit/delete in Google Calendar
  web and web changes in Etar, with no duplicates on a second sync. Verify pagination,
  all-day/DST events, moved/cancelled occurrences, reminders, remote changes and
  deletions, two accounts with identical remote event IDs, expired token recovery,
  permission loss, paused Android sync, offline retry and opt-out during a sync.
  Check that no local edits or unrelated calendars were overwritten/deleted.
- Geofence delivery survives client unbinding, app backgrounding, process recovery,
  Doze and network changes. Check caller isolation, permission revocation, cancelled
  pending intents, expiration, limits and replacement. Measure idle/battery use and
  transition latency outdoors with actual fixes; the synthetic GPS fixture cannot
  establish those properties.
- A no-wipe upgrade preserves accounts, location provider choice, sync opt-ins and
  app registrations. Off services remain Off. Reboot recovery follows each API's
  native semantics; clients re-register geofences after reboot.

CI builds Core/Companion, runs the host regressions, checks notices/version inputs,
and runs lint. A green PR is source validation; product pins, signing, OTA and these
live acceptance receipts are separate delivery steps.
