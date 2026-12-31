# OpenLink: the control channel between OpenVitals and OpenWatch

Version 7, draft. Health data travels through Health Connect. OpenLink carries what Health
Connect cannot: a body profile, the user's goals and limits, the state of paired devices, a
request to start or stop a recording on a wearable, the live samples a recording needs
while it runs, where a recording stands for a wearable to show it, the elevation tiles one app holds that the other corrects altitudes with, a
run's dynamics, and the ECGs a watch recorded. It is an
Android IPC contract: a bound service with an AIDL interface, a trust store on the host, and
a consent screen. No network, no account, no server.

## Roles

- **Host**: the app that owns a capability and exports the service. In version 1 OpenWatch is
  the only host.
- **Client**: the app that binds and calls. In version 1 OpenVitals is the only client.

A host may also be a client of another host; the roles are per capability, not per app.

## Transport

The host exports one `Service` whose binder implements `IOpenLinkHost`. A client finds it by
the action `tech.mmarca.openlink.action.HOST` and the host's package name, and binds with
`Context.bindService`. Every call carries the caller's identity in the binder: the host reads
`Binder.getCallingUid()`, resolves the package and its signing certificate, and decides from
its trust store. Nothing in a request is trusted as identity.

Events flow back through `IOpenLinkListener`, registered over the same binding. The host
calls back only a client that is currently bound and trusted for the capability the event
belongs to. A client that unbinds, crashes or is revoked stops receiving at once.

Requests are oneway where they are notifications (`setBodyProfile`, `requestSync`,
`startRecording`, `stopRecording`), and synchronous where they return state (`hello`,
`getDevices`, `getBodyProfile`). Synchronous calls return within a few milliseconds from the
host's in-memory state; the host never blocks a call on Bluetooth or Health Connect.

### Why a bound service

A broadcast cannot answer and cannot prove who sent it. A `ContentProvider` can prove the
caller but has no event path. A bound service gives both, plus a death notification when
either side goes away.

## Identity and permission

The host exports the service with no `android:permission`. A client lists the host in
`<queries>` (`<package android:name="tech.mmarca.openwatch" />`), or the service is invisible
to `bindService` on Android 11 and newer. The host needs no `<queries>` entry for its clients:
an app that binds to a service is visible to it.

An earlier draft guarded the service with a `normal` permission the host defined. It protected
nothing (any app may ask for a normal permission and gets it at install), and it broke the
link in the common case: Android grants a custom permission only if its definer is installed
first, so a client installed or updated before the host was refused the binding until it was
reinstalled. A client may keep the `<uses-permission>` for an older host; a host ignores it.

Trust is the host's decision, made per call from the caller's identity: the host resolves
`Binder.getCallingUid()` to its one package (a uid shared by several packages is refused) and
the SHA-256 of its current signing certificate, and looks that pair up in its trust store.
From API 28 the host also reads the certificates the key was rotated from
(`signingCertificateHistory`, APK signature scheme v3). The platform proves that lineage, so
trust given to a past certificate carries over to the current one, and the record moves to
the current one. An app signed by several certificates has no rotation; its identity is all
of them, as their sorted digests joined by `+`. A
`signature|knownSigner` permission would do part of this in the platform, but only from
Android 12, and the apps run from Android 8; the trust store works the same on every version.

The host carries a list of its first-party clients: each package name with the SHA-256 of
the certificates that package is signed with (for OpenWatch, `tech.mmarca.openvitals` with
OpenVitals' release upload certificate and its Play app-signing certificate). A caller with
one of these names under one of its own certificates is trusted without a prompt. The name
and the key count together: the same key under another package name asks like any other app.

Any app may be a client. One that is not on the list asks the user once, and is then trusted
under the key it asked with. Nothing in the protocol favours a first-party app beyond that
skipped prompt.

### The client checks its host too

A client sends its host the body profile and takes readings from it, so it must know who the
host is; a package name alone proves nothing, since any app may be installed under a free
name. Before it binds, and again when the binding arrives, `OpenLinkClient` reads the host
package's signing certificate. It binds only a host signed by one of the certificates the
client app ships as its first-party host's, or by the certificate the user approved. For any
other host it reports `HostUntrusted` with the certificate's digest, binds nothing and sends
nothing (a host whose certificate cannot be read is such a host, with an empty digest); the app asks the user and calls `trustHost(digest)`. The approval is for that
certificate, so the same package under another one asks again, and a key rotated from a known
or approved one carries its trust. A third-party host is therefore one question away, as a
third-party client is.

## Trust store

The host keeps, per client package, a record:

| Field | Meaning |
| --- | --- |
| `packageName` | the client |
| `signerSha256` | the signing certificate the trust was given to |
| `state` | `PENDING`, `TRUSTED`, `BLOCKED` |
| `capabilities` | the granted subset of `profile`, `devices`, `recording`, `live`, `settings`, `elevation` |
| `updatedAt` | when the trust last changed |
| `lastSeenAt` | when the client last said hello or went away |
| `profileReceivedAt` | when the host last took a body profile from it |
| `revoked` | the capabilities the user took back or did not grant |
| `knownSigner` | whether its last hello came as a first-party client |

Rules:

1. A hello from an unknown package creates a `PENDING` record and returns a state with trust
   `PENDING` and no capabilities. The host lists it on its Connected apps screen with its
   icon and the capabilities it asked for, with Allow and Block. It raises no card or
   notification on its own, because any app can say hello. The client launches the host's
   consent activity through the `PendingIntent` returned in `hello()`, from a tap.
2. A client signed by a known signer is recorded `TRUSTED` with every capability it asked for,
   on its first `hello()`, without a card. One still `PENDING` from before its signer was known
   (a host update added it) becomes `TRUSTED` on its next `hello()`; a `BLOCKED` one stays. It still appears under Settings, Connected apps, and can be revoked there. A later `hello()`
   gives it what a newer build newly asks for, never what the user took back.
3. A changed signing certificate on a known package drops the record to `PENDING` and clears
   the capabilities, as the Wear OS link does for a reinstalled phone. The old trust never
   carries over to a new signer, except to a key rotated from the trusted one (see Identity
   and permission).
4. `BLOCKED` is final until the user clears it in Settings, whatever signing certificate the
   package comes back under. A blocked client's calls return `OpenLinkState(BLOCKED)` and
   nothing else: it registers no listener, so it hears of an unblock at its next `hello()`.
5. Revoking a capability takes effect on the next call and closes any live subscription
   under it immediately. It stays revoked until the user grants it again, for a first-party
   client too.
6. A capability a client did not ask for in `hello()` is never granted to it.
7. The host keeps at most 10 `PENDING` records and drops the oldest first. A `PENDING` record
   not seen for 30 days is dropped. Both are checked on every `hello()`, whoever says it. Any
   app can say hello, so it must not fill the host's screens; its version label is cut to 64
   characters.
8. A client that is bound says no `hello()` until it rebinds, so its record is never dropped
   under it: it is not pruned, and forgetting it starts its record over as its first `hello()`
   left it (`PENDING`, or `TRUSTED` for a first-party client).
9. A first-party client that comes back under another of its listed certificates (the same
   app from another channel) is the same client: what the user revoked stays revoked.

The consent screen names each capability in plain words:

| Capability | Shown as |
| --- | --- |
| `profile` | "Send its body profile (birth year, sex, height, weight) to OpenWatch" |
| `devices` | "See your paired watches and scale, their battery and last sync, and start a sync" |
| `recording` | "Start and stop a recording on your watch when it records an activity" |
| `live` | "Receive heart rate, cadence and power from your watch while it records" |
| `settings` | "Share your goals, limits and display choices with OpenWatch, both ways" |
| `elevation` | "Give OpenWatch a copy of its elevation tiles, to correct the altitude a watch recorded" |
| `dynamics` | "Read each run's cadence, ground contact, impact and arm swing from your watch's motion sensors" |
| `ecg` | "Read the ECGs you recorded on your watch, with their traces" |

### What the host shows

The host's Connected apps screen tells, per client, whether it is in use now (bound with a
listener) or when it was last connected, which sessions it holds ("Recording: streaming heart
rate from Venu 3") and when its profile last arrived. While a live subscription runs the host
shows a notification naming the client, so a watch's radio is never kept busy unseen. A
client that stops clears its listener before it unbinds; one that unbinds without doing so
leaves when the last binding to the service goes.

## Protocol

```
interface IOpenLinkHost {
    OpenLinkState hello(in OpenLinkHello hello);
    void setListener(IOpenLinkListener listener);                 // one per client app; null clears
    // profile
    oneway void setProfile(in OpenLinkProfile profile);
    OpenLinkProfile getProfile();
    // devices
    List<OpenLinkDevice> getDevices();
    oneway void requestSync(String deviceId);
    // recording
    oneway void startRecording(in OpenLinkRecordingRequest request);
    oneway void stopRecording(String sessionId);
    // live
    oneway void subscribeLive(in OpenLinkLiveSubscription subscription);
    oneway void unsubscribeLive(String sessionId);
    // recording, version 2 (appended last: the transaction codes of version 1 stay)
    oneway void pauseRecording(String sessionId, long atMillis);
    oneway void resumeRecording(String sessionId, long atMillis);
    // settings, version 3 (appended last)
    oneway void setSettings(in OpenLinkSettings settings);
    OpenLinkSettings getSettings();
    // elevation, version 4 (appended last)
    oneway void setElevationTiles(in OpenLinkElevationTiles tiles);
    // dynamics, version 4 (appended last)
    List<OpenLinkRunDynamics> getRunDynamics(long sinceMillis);
    // ecg, version 5 (appended last)
    List<OpenLinkEcgRecording> getEcgRecordings(long sinceMillis);
    // progress, version 6 (appended last), under recording
    oneway void setRecordingProgress(in OpenLinkRecordingProgress progress);
    // recording, version 7 (appended last)
    oneway void lapRecording(String sessionId);
}

oneway interface IOpenLinkListener {
    void onStateChanged(in OpenLinkState state);                  // trust or capabilities changed
    void onProfileChanged(in OpenLinkProfile profile);
    void onDevicesChanged(in List<OpenLinkDevice> devices);
    void onRecordingStateChanged(in OpenLinkRecordingState state);
    void onLiveSamples(in OpenLinkLiveBatch batch);
    // version 2 (appended last), sent only to a client that negotiated version 2
    void onDataWritten(in OpenLinkDataWritten written);                // capability devices
    // version 3 (appended last), sent only to a client that negotiated version 3
    void onSettingsChanged(in OpenLinkSettings settings);              // capability settings
    // version 4 (appended last), sent only to a client that negotiated version 4
    void onElevationTilesChanged(in OpenLinkElevationTiles tiles);     // capability elevation
    // version 7 (appended last), sent only to the client that owns the session and negotiated version 7
    void onRecordingMetrics(String sessionId, in OpenLinkLiveMetrics metrics);   // capability recording
}
```

`OpenLinkHello` carries `protocolVersion`, `appVersion`, and `requestedCapabilities`.
`OpenLinkState` carries `protocolVersion`, `trust` (`PENDING`, `TRUSTED`, `BLOCKED`),
`grantedCapabilities`, and `consentIntent` (a `PendingIntent` to the host's consent screen,
present while pending). A client sends it from a tap in its visible activity, with
`ActivityOptions` that lend its foreground to the launch (`OpenLinkClient.openConsent`): from
Android 14 the system blocks it otherwise, since the host that made it is in the background.

A recording session and a live subscription belong to the client that opened them: their
events go to it alone, another client cannot stop, pause or resume them, and they end when their
owner loses the capability, unbinds or dies. The one exception is a session in `RECORD` mode
(below): the wearable records it, so it goes on when its owner unbinds or dies, and ends when the
owner stops it, when the owner loses the capability, or when the host reports it `STOPPED` or
`FAILED`. The owner takes such a session back by sending the same request again; the client
library holds its requests in memory only, so an app that wants its session back after its own
process died keeps the request itself. A start for a session the host has already ended is not
a new workout: the host answers it with the session's final state (it remembers the last 16), and
the client library drops a `RECORD` session once it hears `STOPPED` or `FAILED`.

A session has no time limit and a start no rate limit: only a client the user trusts with
`recording` can open one, an activity may last a day, and a start that follows a stop at once
is an ordinary correction. What bounds a session is its owner's binding, and the notification
the host shows while one runs.

Every call under a capability the caller lacks is a no-op that logs a count; synchronous ones
return an empty result. The host never throws across the binder for a permission question,
so an old client never crashes against a stricter host.

### Live figures of a recorded workout

From version 7 a host whose device offers the recording feature `LIVE_METRICS` may push the live
figures of a `RECORD` workout with `onRecordingMetrics(sessionId, metrics)`, a few a minute while it
runs. `OpenLinkLiveMetrics` carries `elapsedSeconds` (a pause not counted), `heartRateBpm`, `zone`
(1 to 5), `distanceMeters`, `speedDmPerSecond` (decimetres a second), `altitudeMeters`, `stepIndex`
and `stepRemainingSeconds` (the step of the plan, 0 first), `lapCount` and `atMillis` (the phone's
clock). Every figure but `atMillis` is nullable: null is a figure the device does not have, never
zero. A reader drops a figure out of range (it does not clamp it) and a message with no figure.

- The host sends them only to the client that owns the recording session, trusted with the
  `recording` capability and speaking version 7. No other client hears them, and nothing else
  carries them: they are never a Health Connect record, never logged, and not kept after the
  session ends.
- `lapRecording(sessionId)` asks the device for a lap, or the next step of its plan. The host
  hands it on only for a recorded workout the caller owns that is not being stopped, and the
  client library sends it only when the host speaks version 7 and the session's device offers
  `LAP`. It is a moment, not a state: it is not kept for a reconnect.
- A new enum name in `recordingFeatures` is skipped by a reader that does not know it, so an older
  client sees the device without the feature.

### Versioning

`protocolVersion` is an integer, 7 in this version. Version 7 adds `lapRecording`,
`onRecordingMetrics` and `OpenLinkLiveMetrics`, the recording features `LIVE_METRICS` and `LAP`, and the
optional request fields `maxHeartRateBpm`, `zoneBounds` and `units` (see Live figures of a recorded
workout below); a side that negotiated an older version sends and hears none of them: a version 6 host
has no `lapRecording` (the client library does not send it) and a version 6 client has no
`onRecordingMetrics` (the host does not send it). Version 6 adds `setRecordingProgress` under
`recording` (see Recording progress below); a side that negotiated an older version sends and takes
none. Version 5 adds the `ecg` capability and
`getEcgRecordings` (see ECG below). Version 4 adds the `elevation` capability,
`setElevationTiles` and `onElevationTilesChanged` (see Elevation tiles below), and the `dynamics`
capability and `getRunDynamics` (see Run dynamics below); a side that
negotiated an older version hands over and holds no tiles. Version 3 adds the `settings` capability,
`setSettings`, `getSettings` and `onSettingsChanged` (see Settings below); a side that
negotiated an older version sends and accepts no settings. Version 2 adds `RECORD` mode, the `PAUSED`
phase, `pauseRecording` and `resumeRecording`, the workout summary, `onDataWritten`, and the
device fields `recordingFeatures`, `exerciseTypes`, `measurements`, `lastSyncResult` and
`lastSyncAttemptAtMillis`. A client sends `RECORD` only when the host answered version 2 or higher (a host
on version 1 would ignore `mode` and stream instead); the client library fails such a request
itself with the reason `unsupported`. A host never reports `PAUSED` to a client that negotiated
version 1, which reads an unknown phase as `FAILED`: it reports `RECORDING` instead. Both sides send theirs in `hello()`; the
host answers with `min(client, host)`, and both speak that version. Every parcelable is written as one `Bundle`:
a reader ignores keys it does not know and defaults the ones it does not find, so either side
may add a field. A method is never removed; a retired one becomes a
no-op. A new capability is a new name in `requestedCapabilities`, ignored by an older host. A capability that came with a later version (`OpenLink.CAPABILITY_SINCE`) is granted only to a client that negotiated that version, so a check of the grant covers the version too.

### Data types

- `OpenLinkProfile`: `birthYear`, `sex` (`FEMALE`, `MALE`, or null), `heightCm`, `weightKg`,
  `restingHeartRateBpm`, `maxHeartRateBpm`, all nullable, and `updatedAtMillis`. The last
  writer wins; each side keeps the time of its last change and ignores an older copy.
- `OpenLinkRunDynamics` (version 4): `workoutStartMillis`, `deviceId`, and its minutes as
  columns, an array each: `startMillis`, `steps`, `cadenceSpm`, `stepTimeCvPercent`, `contactMs`,
  `flightMs`, `impactG`, `swingDeg`, `forearmTiltDeg`, `impactAsymmetryPercent`,
  `contactAsymmetryPercent`. `contactMs`, `flightMs`, `swingDeg`, `forearmTiltDeg` and the two
  asymmetries may be unknown, NaN in their column; a missing column reads as unknown, or as zero
  for a figure every minute has. At most
  `OpenLinkRunDynamics.MAX_MINUTES` (a day) per run; see Run dynamics.
- `OpenLinkEcgRecording` (version 5): `startMillis`, `deviceId`, `sampleRateHz`, the trace as
  `microvolts` (16-bit integers, its height relative, not calibrated; `Short.MIN_VALUE` for a
  sample not got, at most `OpenLinkEcgRecording.MAX_SAMPLES`), `bpm` (nullable) and `rhythm`
  (nullable: `SINUS_LIKE`, `REGULAR`, `IRREGULAR`, `UNCLEAR`; a name a reader does not know reads
  as null); see ECG.
- `OpenLinkSettings` (version 3): settings by key, each with its numbers and `updatedAtMillis`;
  see Settings.
- `OpenLinkElevationTiles` (version 4): a set of tiles, each with `latitude` and `longitude` (the
  south-west corner of its one-degree cell), `sizeBytes`, `modifiedAtMillis` and, on a tile a
  client hands over, `descriptor`; see Elevation tiles.
- `OpenLinkDevice`: `id`, `displayName`, `kind` (`WATCH`, `BIKE_COMPUTER`, `SCALE` so far),
  `integration` (`GARMIN`, `WEAROS`, `XIAOMI` so far), `connection` (`CONNECTED`, `DISCONNECTED`,
  `UNKNOWN`), `batteryPercent`, `batteryUpdatedAtMillis`, `lastSyncedAtMillis`, `syncing`,
  `supportsSync`, `supportsRecording`, `liveSampleTypes`, `storedLiveSampleTypes` (the live
  types another app already writes to Health Connect; see What a recording session means in
  `STREAM` mode), and from version 2 `recordingFeatures`
  (subset of `GPS`, `HEART_RATE`, `PAUSE`, `AUTO_PAUSE` and from version 7 `LIVE_METRICS`, `LAP`: what the device does when it records a
  workout of its own), `exerciseTypes` (the Health Connect exercise types it can record itself),
  `measurements` (subset of `HEART_RATE`, `HRV`, `SPO2`, `SKIN_TEMPERATURE`: what it measures),
  `lastSyncResult` (`SUCCEEDED`, `INTERRUPTED`, `PERMISSION_MISSING`, `DISCONNECTED`, `FAILED`)
  and `lastSyncAttemptAtMillis`; `lastSyncedAtMillis` stays the last sync that succeeded.
  `kind` and `integration` are open sets: a host names a new kind of device, or a new
  integration, without a new protocol version, and a reader keeps a device whose kind or
  integration it has no constant for. A name is an upper-case letter followed by up to 31
  upper-case letters, digits or underscores; a device without one is dropped. A reader on a
  library from before open sets drops a device of a name it does not know, so a new name
  reaches only clients that took the newer library; the known names cross unchanged.
- `OpenLinkRecordingRequest`: `sessionId` (chosen by the client, unique), `exerciseType`
  (the Health Connect exercise type), `startedAtMillis`, `deviceId` (null: every device that
  supports recording), and from version 2 `mode` (`STREAM`, the default, or `RECORD`; `deviceId`
  is required in `RECORD`). A `RECORD` request may carry a `goal` the wearable shows and cues on:
  `time:<seconds>`, `distance:<metres>`, `calories:<kcal>`, `zone:<1-5>`,
  `pace:<metres>:<seconds>` or `interval:<work s>:<rest s>:<rounds>` (a lower-case name and up
  to three numbers of up to six digits), or a plan: `plan` and one to 20 steps, colons before
  each, a step a distance in metres (`d<metres>`) or a time in seconds (`t<seconds>`) and, to hold
  a pace, `p<fastest>-<slowest>` in seconds a kilometre (three digits each, the fastest first). From version 7 a `RECORD` request may also carry `maxHeartRateBpm`
  (30 to 250; the wearable computes its zones from it), `zoneBounds` (the lowest heart rate of each
  zone, zone 1 first, strictly rising, at most five, each 30 to 250; anything else counts as none)
  and `units` (`METRIC` or `IMPERIAL`); a field a wearable has no use for is ignored, and a host
  from before version 7 never reads them.
  `plan:d2000:d3000p240-299:d2000:d3000p240-299:d2000` is two kilometres easy, three at 4:00 to
  4:59, two easy, three at that pace again and two to cool down. A reader drops anything else.
  It needs no version: a host or wearable that does not know it, or cannot measure it, ignores
  it and records without. What became of it reaches the owner only through what the wearable
  writes to Health Connect.
- `OpenLinkRecordingState`: `sessionId`, `deviceId`, `phase` (`STARTING`, `RECORDING`, `PAUSED`
  from version 2, `STOPPED`, `FAILED`), `reason` (a code: `no_device`, `not_connected`,
  `unsupported`, `stopped_by_client`, `host_stopped`, and from version 2 `stopped_on_device`,
  `busy`, `no_association`, `no_gps`), `atMillis`, and from version 2 `summary`.
- `OpenLinkWorkoutSummary` (version 2), with `STOPPED` of a recorded workout: `zoneSeconds` and
  `zoneLowerBoundsBpm` (per heart-rate zone, zone 1 first), `trimp`, `heartRateRecovery1MinBpm`,
  `heartRateRecovery2MinBpm`, all optional. Only what Health Connect has no type for: pauses go
  to Health Connect as pause segments and splits as laps. The host may report `STOPPED` again
  with a fuller summary once the recovery is known; it reaches the owner like the first.
- `OpenLinkDataWritten` (version 2): `recordTypes` (Health Connect record names without
  "Record", such as `HeartRate`), `fromMillis`, `toMillis`, `deviceId`. The host wrote new data
  to Health Connect; no values. A client reads Health Connect again instead of polling it.
- `OpenLinkLiveSubscription`: `sessionId`, `types` (subset of `HEART_RATE`, `STEPS`,
  `CADENCE`, `POWER`, `CYCLING_CADENCE`, `CYCLING_SPEED`, `CYCLING_DISTANCE`, `RUNNING_SPEED`),
  `deviceId`.
- `OpenLinkLiveBatch`: `sessionId`, `deviceId`, and samples (`type`, `atMillis`, `value`),
  batched by the host at most once a second. The host stamps each sample; the client takes
  `atMillis` as the sample's time.

### Settings (version 3)

What the user chose in one app and the other app shows or uses: a daily goal, their own heart
rate zone limits. Both sides keep them; each change carries its time, and the newer value wins
key by key, so a goal changed in one app and a limit changed in the other both survive. A
sender sends the keys it changed; the host sends all of its own with `onSettingsChanged`. An
empty value is a cleared setting, so a removal crosses too.

The host answers every `setSettings` with `onSettingsChanged`: all its settings as it holds
them after the change. The host app sends it with its publish, once it holds the change, and
publishes after every `setSettings`, even one that changed nothing; when nothing reached the host
app (every entry dropped, or the app failed), the library answers with the settings as they are.
That answer is the receipt, and the caller reads the outcome of each key it sent from it:

- the key holds the time the caller sent: taken;
- it holds a later time: a newer change elsewhere won;
- it holds an earlier time or is missing: dropped (a key or value the host does not accept).

The answer goes to every client trusted with settings, as any publish does. Each one carries all
of the host's settings, so a client replaces what it held with it.

The transport does not know any one setting: a new one is a row in the table below and an
entry in `OpenLinkSettingKeys`, with no new method, no new protocol version and no new consent.
What keeps the capability from becoming a way to carry anything:

- **Numbers only.** A value is a list of numbers of the length its key fixes, each within the
  key's range. No text, no names, no identifiers.
- **Known keys only.** A key not in `OpenLinkSettingKeys` is dropped, by the library on both
  sides, before the app sees it. So is a value that does not fit its key, a change without a
  time. A time more than a day ahead of the receiver's clock counts as the receiver's now: kept,
  it would pin a value the other side could never replace. A side that keeps settings passes what
  it holds through the same check before it merges, so its own clock, once put right, does not pin
  one either.
- **What may be a key.** A choice the user made: a goal, a limit, a unit. Never a reading or
  anything derived from one (a heart rate, a weight, a sleep score): that is health data, and it
  travels through Health Connect or the `profile` capability, under their own consent.
- **The user's, not a device's.** A setting holds for the user in every app and on every
  device. A setting of one watch is not a key: the name of a key is fixed, so it cannot name a
  device.
- **A key never changes.** Once released, its count, range and whole-number rule stay. A side
  with an older library drops a value outside the key as it knew it, without a word, so a wider
  range or another count is a new key name. A new key works once both apps carry a library that
  lists it; until then the side without it drops it.
- **Whole numbers where the key says so.** Every key below takes whole numbers; a unit or a
  choice of several is a whole number, its meaning in the key's row.
- **Its own consent.** `settings` is a capability like the others: asked for in `hello()`,
  shown on the consent screen, revocable. The host grants it only to a client that negotiated
  version 3, so without it, or below version 3, nothing crosses. The
  consent names the kind of data (goals, limits, display choices), not each key, so a new key of
  that kind needs no new consent. A key of another kind needs a new capability.
- Logs count dropped settings; they never name a key's value.

| Key | Numbers | Range | Meaning |
| --- | --- | --- | --- |
| `goal.steps` | 1 | 100 to 100 000 | daily steps |
| `goal.active_calories_kcal` | 1 | 10 to 5 000 | daily active energy, kcal |
| `goal.sleep_minutes` | 1 | 60 to 900 | sleep per night, minutes |
| `goal.distance_meters` | 1 | 100 to 100 000 | daily distance, m |
| `goal.floors` | 1 | 1 to 500 | floors climbed per day |
| `goal.elevation_meters` | 1 | 1 to 5 000 | daily ascent, m |
| `goal.water_ml` | 1 | 100 to 10 000 | daily water, ml |
| `zones.lower_bpm` | 5 | 30 to 250, rising | the user's own lowest bpm of zones 1 to 5 |
| `units.system` | 1 | 0 to 2 | how the apps show a measurement: 0 as the phone's region measures, 1 metric, 2 imperial |
| `water.quick_sizes_ml` | 3 | 1 to 5 000 | the three drink sizes the user adds with one press, ml, in the order a watch lists them; two may be the same |

### Elevation tiles (version 4)

A recorded altitude drifts with the weather or is noisy GPS; an app that holds elevation tiles
replaces it with the terrain's height. The user imports those tiles into one app. The
`elevation` capability hands them to the host, so the host corrects what it writes with the same
tiles and the user does not import them twice. They go one way, from the client to the host.

A tile is an SRTM `.hgt` file: a grid of heights over a one-degree cell, big-endian signed 16-bit
samples, 3601 x 3601 of them (1 arc-second, 25 934 402 bytes) or 1201 x 1201 (3 arc-second,
2 884 802 bytes). It is named by its cell: `latitude` from -90 to 89 and `longitude` from -180
to 179, the south-west corner, so 45 and 7 is the cell from 45 to 46 N and 7 to 8 E.
`modifiedAtMillis` is when its holder got the file, and changes when the file is replaced. Two
tiles are the same file when their cell and size agree and their times agree to the second,
since a file system may keep a file's time no finer.

`setElevationTiles` carries every tile the client holds; an empty set says it holds none. The
host holds one set, the last client's:

- a tile with a `descriptor` (a `ParcelFileDescriptor` open for reading) is copied, off the
  binder thread, and kept with the time the client named;
- a tile without one changes nothing: the host keeps what it holds of that cell, and the tile
  is still missing if that is another file or none;
- a tile the host holds of a cell the set does not name is deleted.

A host may leave an empty set from a client that handed it no tiles without effect, so an app
that holds none does not take away the tiles another app gave.

The host then answers with `onElevationTilesChanged`: every tile it holds, without descriptors.
It answers every `setElevationTiles`, also one that changed nothing, and sends the same when
its tiles change for another reason. The answer goes to every client trusted with `elevation`.

The client library drives the exchange from that answer. On every connection, and whenever the
app changes what it shares, it names its tiles without a file. Each answer says what the host
lacks, and the library names its tiles again with the files of up to 4 of those, until an answer
lacks none. A tile is offered with its file once per connection: one the host did not keep (no
room, a file that changed underneath) waits for the next connection. A host that already holds
everything is asked for nothing but the first call.

What keeps the capability from becoming a way to carry anything:

- **One kind of file.** A tile's size is one of the two grids', its cell is on the globe and its
  time is set, or it is dropped, by the library on both sides, and its descriptor closed. The
  host reads the bytes only as heights.
- **Bounded.** A set names at most 256 tiles and one cell once; a call hands over at most 4
  files. The host stops reading a file at the size the tile named.
- **Not health data.** A tile is public terrain data. The set of cells does say which regions
  the user has tiles for, so it is under its own consent and never logged: logs count tiles.
- **Its own consent.** `elevation` is a capability like the others: asked for in `hello()`, shown
  on the consent screen, revocable. The host grants it only to a client that negotiated
  version 4. A host should delete the tiles once the client that handed them over is no longer
  trusted with the capability.
- **The descriptors are closed.** The client library closes the ones it opened once the call is
  made (the binder sent its own copies); the host app closes the ones it was handed; the
  library closes the ones of a caller without the capability, of a dropped tile and of a call
  the host app threw on.

### Run dynamics (version 4)

How a run went, minute by minute, from the watch's accelerometer and gyroscope: cadence, the
variation of the step time, an estimate of ground contact and flight time, the impact at the
wrist, the arm's swing and carriage, and the difference between the two feet. Health Connect has
no record type for any of these; the run itself (its session, route, heart rate, steps and
cadence) is in Health Connect, and `workoutStartMillis` is the start of that run's exercise
session, which is how a client joins the two.

- **Read, not pushed.** `getRunDynamics(sinceMillis)` answers with a page of the runs that started
  after `sinceMillis`, oldest first: runs until `OpenLinkRunDynamics.MAX_MINUTES_PER_ANSWER` minutes
  (a day's, about 130 KB, far under the binder's limit) are in, always the first one, and every run
  that started with the last one in. A client asks again after the last one's start until the
  answer is empty. The library pages (`OpenLinkRunDynamics.page`); the host answers from memory, at once. When it comes to hold a new run's dynamics it
  announces a write with `onDataWritten` (record type `ExerciseSession`), so a client reads again
  then instead of polling.
- **Its own consent.** `dynamics` is granted only to a client that negotiated version 4.
- **Estimates.** The wrist damps the landing and adds the arm's motion: contact and flight are a
  trend over runs, not calibrated values. The calculation is health-calculations'
  `RunningDynamics`, the same in both apps.
- The raw motion samples never cross; only the minutes do.

### ECG (version 5)

The ECGs recorded on a wearable, finger on its crown or bezel and the other wrist under it: one
lead, the trace with the heart rate counted on it and the wearable's description of the rhythm.
Health Connect has no record type for an ECG, so a client that wants the strip itself, for a
report a doctor reads, gets it here.

- **Read, not pushed.** `getEcgRecordings(sinceMillis)` answers with a page of the recordings
  that started after `sinceMillis`, oldest first: recordings until
  `OpenLinkEcgRecording.MAX_SAMPLES_PER_ANSWER` samples (two minutes at 500 Hz, 120 KB) are in,
  always the first one, and every one that started with the last one in. A client asks again
  after the last one's start until the answer is empty. The library pages
  (`OpenLinkEcgRecording.page`); the host answers from memory, at once. No write is announced
  for a new ECG: a client reads when it needs them, as when the person builds a report.
- **Its own consent.** `ecg` is granted only to a client that negotiated version 5. Like any
  capability, a first-party client gets it when it first asks (Trust store, rule 2); any
  other client, one already trusted too, only when the person grants it, and the person can
  take it back on its own.
- **No finding.** `rhythm` is a description of the trace, not checked against clinical
  recordings; a client shows it as such and draws no medical conclusion from it.
- **A shape, not a voltage.** The trace is in microvolts as a unit, but a wearable's sensor need
  not be calibrated, and the host may scale each recording to draw well (OpenWatch sets its
  99.9th percentile at 1.5 mV). Its shape and timing are the recording's; its height is
  relative, from one recording to the next too. A client draws it on paper for the shape and the
  rhythm and reads no amplitude off it.

### Delegated recording (version 2)

In `RECORD` mode the wearable records the whole workout and the host saves it to Health Connect;
the client only controls it. Whoever records, writes: one recorder, one session in Health Connect,
nothing merged.

The host library (`OpenLinkSessions`) enforces every rule that needs no device, so each host app
does not build them again, and hands the host app only what changes a workout:

- A request in `RECORD` mode needs a `deviceId`; without one it gets `FAILED`, reason
  `no_device`. Its session id is at most 128 characters and not blank (else `FAILED`, reason
  `unsupported`; a stream session keeps version 1's ids), and one app holds at most 4 recorded
  workouts at once (more get `FAILED`, reason `busy`, as does a `RECORD` start under the id of
  the app's own stream session or of another app's session).
- A repeated start, pause, resume or stop changes nothing and is not handed on. A repeated start
  is answered with the workout's last reported state, so a client that reconnects learns where
  the workout stands; a repeated pause or resume, too. A repeated start of a workout the host
  app has reported nothing of since it was handed the start (it dropped it, or the host
  restarted) is handed on again. A start the host app throws on gets `FAILED`, reason
  `not_connected`. A start that got `FAILED` before the workout ran, from the library or from the
  host app (`busy`, `not_connected`), uses up nothing: it may be tried again with the same
  session id. A workout ran once the host app reported it `RECORDING` or `PAUSED`; its end, a
  failure included, is remembered like any other.
- The host holds the state (recording or paused) with the time of its last change, and drops a
  request older than that. Every time is the phone's clock; a last change stamped later than
  now (a watch's clock ahead, the phone's clock set back) counts as now. A pause or resume the host app
  reports from the wearable counts as a change, so a client's older wish that it replays after a
  reconnect does not undo a press on the watch. A report older than the last change, or one that
  repeats the state, is no change.
- The host takes a pause or resume it hands on as done. The host app reports the state the
  workout is in after each, also when the wearable did not take it, so a request that failed may
  be made again.
- Pause and resume are for `RECORD` only; a stream session has no pause.
- A stop from the owner does not end the session at once: it stays the owner's until the host
  app reports `STOPPED` or `FAILED`, so that end, with the workout's summary, reaches the owner.
  While it is stopping, no pause or resume is handed on. The host app must report an end for every
  stop, also for a device that is gone (`FAILED`, `not_connected`); without one the library takes
  the workout as stopped by the host (`host_stopped`) after 30 minutes and tells the owner, and
  an end reported later still reaches the owner. A workout the owner stopped is not handed to the
  host app as stopped again when its owner loses the capability.
- A recorded workout that ends because its owner lost the capability is remembered as
  `STOPPED`, `host_stopped`, so a start the client replays once it has the capability again does
  not begin a new workout. The client library, too, drops a recorded workout a host had once it
  hears the capability is gone, and reports it `STOPPED`, `host_stopped`; so too one it stopped
  whose end it has not heard.
- An ended workout is remembered for its owner: another app may use the same session id. A host
  app that offers recorded workouts names the owner of each report
  (`publishRecordingState(state, packageName)`), so a fuller end reaches its owner and does not
  end the other app's. A report without one (a version 1 host app) that is older than the other
  app's start is taken as about the ended workout.
- A stop for a session the caller does not hold is answered with its end: the remembered one if
  the workout ended, else `STOPPED`, `stopped_by_client` (the host never began it).
- Only the owner may pause, resume or stop it, and it outlives its owner's binding (above).

What the host app enforces, because it knows its devices: one workout per device (a request for
a device that records already gets `FAILED`, reason `busy`), and that the wearable controls too.
A pause, resume or stop on the wearable reaches the owner through `onRecordingStateChanged` (a
stop with the reason `stopped_on_device`), so the owner holds no state of its own that could
disagree with the host's.

The client library delivers what it was asked while it was not connected, since such a session
outlives the binding: a stop of a `RECORD` session is sent on every connection until its end
comes, so an end reported while the client was away is asked for again (one no host was sent
yet ends at once, `STOPPED`, `stopped_by_client`). A start under the id of another of the app's
sessions gets `FAILED`, reason `busy`, and leaves that session as it was. The last
pause or resume is sent again, with the time it was asked, after the start it replays, unless the
host has since reported a newer state. It takes in the end of a workout it stopped, and a fuller
end of one that ended, for the last 16 such workouts; in memory only, so a later summary for a
workout whose client process died meanwhile comes back through the replayed start.

### What a recording session means in `STREAM` mode (version 1)

Neither a Garmin watch (over the protocol OpenWatch speaks) nor the OpenWatch Wear OS app
can be told to start a workout of its own. A session therefore means: the host keeps the
wearable's live readings flowing for the session's length, reports `RECORDING` once the first
reading arrives (or `FAILED` with a reason), and serves them to a live subscription under the
same session id. The recording itself, the route and the exercise session are the client's,
as before; the wearable adds its heart rate. When a watch gains a workout command, the same
request starts it, and `exerciseType` tells it what to record.

### Recording progress (version 6)

Some wearables can show a workout the phone runs: a Huawei band shows the phone's time, distance,
speed and calories on its screen and adds its own heart rate, as the vendor's app drives it. The
owner of a `STREAM` session tells the host where its recording stands with
`setRecordingProgress(OpenLinkRecordingProgress)`: `sessionId`, `atMillis` (the client's clock),
`phase` (`RECORDING`, `PAUSED` or `STOPPED`), `elapsedSeconds` (pauses left out), and, each
optional, `distanceMetres`, `speedMetresPerSecond` (now), `averageSpeedMetresPerSecond`,
`maxSpeedMetresPerSecond`, `activeKcal`, `totalKcal` (resting energy included), `ascentMetres` and
`descentMetres`. A figure that is not a number, below zero or beyond any workout is dropped where it
is read (`valid()`).

- **When.** About once a second while the recording runs, and at once on a change of `phase`;
  `STOPPED` before the session's stop. Nothing is kept or replayed: the next one comes a second later.
- **Who.** Only the session's owner, and only a pair that negotiated version 6; the host drops any
  other, and the client library does not send it to an older host. No capability of its own: it
  only shows on the wearable what the client already records, under `recording`.
- **What the host does.** It shows it on the session's device where the device can, and ignores it
  otherwise; a device that shows it may also record the workout itself, which the host then leaves
  out of Health Connect, since the client records it. The device's own readings still come over the
  live subscription.

Version 1 hosts produce `HEART_RATE` (Garmin and Wear OS) and `STEPS` (Garmin). A sample's
value is in the type's unit:

| Type | Value | From |
| --- | --- | --- |
| `HEART_RATE` | beats a minute | a watch, a band, a strap |
| `STEPS` | steps | a watch |
| `CADENCE` | steps a minute | a band showing the workout, a foot pod |
| `POWER` | watts | a power meter |
| `CYCLING_CADENCE` | crank revolutions a minute | a cadence sensor, a power meter |
| `CYCLING_SPEED` | metres a second | a wheel's speed sensor |
| `CYCLING_DISTANCE` | metres the wheel turned since the device's previous `CYCLING_DISTANCE` | a wheel's speed sensor |
| `RUNNING_SPEED` | metres a second | a foot pod |

`CYCLING_DISTANCE` is a step, not a total, so a sensor that drops and comes back loses only
what it measured while it was away; the client adds the steps up. The last four came after
version 6 with no version of their own: a side that does not know a type drops it, in a
subscription and in a batch.

A device may stream readings that are in Health Connect already: earbuds whose own app writes
each heart rate as it measures it, which the host reads back from Health Connect while a session
runs. The device lists those types in `storedLiveSampleTypes`. A client shows such a reading and
counts it in what it works out (zones, a recovery), but writes no record of it, so Health
Connect holds one copy; the workout's heart rate is then the other app's records over the
session. Their readings come late, by the time the host takes to read them, and a client
prefers a device whose readings stream as they are measured when both send one. The field needs
no version: a client that does not know it saves such readings like any other, as it did before.

What the channel never carries: a Health Connect record, a route, a file other than an
elevation tile, a name of a
notification, free text in a setting, or anything that identifies a third person. Log lines on both sides count
calls and name capabilities; they never log a value.

## Library

This repository holds:

- `docs/spec.md`, this document.
- `contract/`: the AIDL files, the parcelables, the constants, and `OpenLinkSigners`, which
  reads a package's signing certificates for both sides. Nothing else.
- `host/`: `OpenLinkHost` (the binder, identity resolution, capability gating, session
  ownership and listener bookkeeping, with the connected clients and held sessions as
  flows), `OpenLinkHostCore` (the trust rules, no Android),
  `OpenLinkTrustStore`, `OpenLinkSessions` (who owns which session, no Android), and
  `OpenLinkHostService`, the exported service the host app subclasses. The app implements
  `OpenLinkHostCapabilities`. A host that offers `RECORD` passes `OpenLinkHost` a
  `sessionStorage` (the trust store's storage will do; the keys do not overlap): running
  `RECORD` sessions and the last 16 ended ones are kept there, so a host that restarts
  mid-workout still knows whose it is and still answers a replayed start with its end. The
  host app keeps its own state of the workout (recording or paused, since when) the same way.
- `client/`: `OpenLinkClient`, which binds, retries with backoff when the host is missing or
  dies, says hello and registers its listener on every connection, replays what the app asked
  for (the profile to push, the sessions and subscriptions it holds), and exposes the state as
  flows: `HostMissing`, `HostUntrusted` (installed under a key neither known nor approved),
  `Unreachable` (installed, but the binding was refused), `Connecting`,
  `Connected` with the host's decision, the time a profile last crossed, and the elevation tiles
  the host holds. The state machine is `OpenLinkClientCore`, tested without Android.

No Hilt, no Compose, no Health Connect, no network. The apps take it as a git submodule at
`openlink/` and a Gradle composite build (`includeBuild("openlink")`), depending on
`tech.mmarca.openlink:host` or `tech.mmarca.openlink:client`. The modules carry the `ci` and
`nightly` build types the apps build. The first third-party client is the trigger for
publishing the modules to Maven Central.
