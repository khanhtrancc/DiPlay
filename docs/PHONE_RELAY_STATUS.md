# Phone relay: status

Shared by the three repos of the phone relay. Keep the copies in Phone-Hub, HU-Controller and DiPlay
(`docs/PHONE_RELAY_STATUS.md`) the same, and update them at the end of every work session.
The design and the measurements are in DiPlay's `docs/PHONE_RELAY.md`.

Last update: 2026-12-20.

## What runs today

CarPlay from DiPlay on phone 1 shows and plays on phone 2, which stands in for the head unit, over
one USB cable (Android Open Accessory).

```
iPhone ─BT+Wi-Fi─► DiPlay (source) ─local socket─► Relay Hub ══USB AOA══► Relay Display (head unit)
```

| Part | Repo, module | State |
|---|---|---|
| Relay protocol library | `relay` in all three repos | Channel frames, control and session messages (video, PCM audio, ducking, touch, keys, keyframe request, appearance), `SessionSender` with control > audio > video priority. Unit tests pass. |
| Relay Hub | Phone-Hub `app` | Accessory link, lists source apps, binds the one the head unit picks, forwards bytes. Status screen (car screen, app on it, installed apps), Log panel, one log file per connection. |
| Relay demo source | Phone-Hub `demosource` | Test source of the control path only: hello, screen size, a status line "demo tick N" each second and a test payload. It sends no video or audio, so the head unit shows only its status screen. |
| Relay Display | HU-Controller `display` | Foreground service holds the link. Full-screen video with a low-latency decoder, audio per kind with ducking, touch and media keys to the source. Home screen with the phone's state and the source apps; Back while a source plays opens it as a menu to switch or stop the source. Log panel, one log file per connection. |
| DiPlay source | DiPlay `common/.../xcertplay/relay/` | `RelaySourceService`: CarPlay over WIRELESS for the head unit, video passed through, audio decoded to PCM on the phone, touch and keys to the CarPlay controller. |

Confirmed on the two phones: video, touch, music, Relay Display in the background and back (picture
returns in about 0.2 s), one USB permission dialog, the new Relay Hub screen, switching sources
from the head unit's menu (DiPlay ⇄ Relay demo and back; CarPlay comes back).

## In progress

Nothing.

## Next

Proposed first: make Relay demo a full test source without an iPhone: a test pattern encoded to
H.264 on the phone, a dot where the head unit is touched (touch-to-picture latency), and a test tone.
Useful on the TS8 to check the decoder, USB bandwidth and latency apart from CarPlay.

1. Run everything on the real head unit (Camry TS8, Android 6.0, 1280 × 720): AOA, decoder latency,
   USB bandwidth, unplug and plug again, phone screen off, stop and start the source.
2. Pin the hub's signing certificate in DiPlay (`PINNED_HUB_SHA256` in `RelaySourceService` is empty).
3. Try Siri, phone calls and the microphone through the relay.
4. Steering-wheel keys: long press (Siri hold), and the head unit's own key events.
5. Location to the iPhone is off in relay mode; decide whether the head unit should send its GPS.
6. A second source: open-headunit (Android Auto), see `docs/PHONE_RELAY.md`, section 9.

## Rules for the next sessions

- **The head unit runs Android 6 to 10.** Optimize and test for those versions, not for the test
  phone. minSdk 23, no AndroidX or other dependencies in `display`. Guard newer APIs with a version
  check; `lintDebug` must pass (it catches `NewApi`). Phone 2 numbers (for example decode time) do not
  hold for the head unit.
- **`relay` is one library in three repos.** Change Phone-Hub, HU-Controller and DiPlay together and
  check that they match (`diff -r Phone-Hub/relay/src HU-Controller/relay/src` and the same against
  `DiPlay/relay/src`).
- **USB only** between phone and head unit; no network.
- **The hub only forwards bytes.** Anything that depends on the source (CarPlay, Android Auto) lives in
  the source app, so a new source needs no hub change.
- **DiPlay changes stay small**, so DiPlay can take new versions from `origin`: new code in
  `common/src/main/java/com/shilapi/xcertplay/relay/`, hooks only in `settings.gradle.kts`,
  `common/build.gradle.kts` and the `common` manifest. No change to DiPlay's own screens, settings or
  strings. Never commit `common/src/main/assets/offline-mfi/` (MFi keys).
- **No network call on the main thread** in the source. Two bugs came from this (`setNightMode`,
  `forceKeyFrame`): each closed the CarPlay session. Use the source's `io` executor.
- **Language:** code, comments, logs, commits and docs in English; only UI text is translated
  (`res/values` English, `res/values-vi` Vietnamese).
- **UI** is built in code with the shared dark palette (background `#101114`, surface `#1E2126`,
  accent `#4C8DFF`), sizes in dp from named constants, and a compact layout below 480 dp of height.
- **Logs:** `DisplayLog` (head unit) and `HubLog` (hub) feed the Log panels and the per-connection
  files in `Android/data/<package>/files/logs/` (newest 20 kept). Periodic lines (pings, link
  counters) are dropped or kept once a minute; keep new periodic lines out of the files the same way.
- **Checks** before a change is done: each repo's command in its `AGENTS.md`.

## Testing with two phones

| Role | Device | adb |
|---|---|---|
| Phone 1 (source + hub) | OPPO CPH1912, Android 8.1, root | `192.168.1.92:5555` (Wi-Fi) |
| Phone 2 (head unit stand-in) | Xiaomi 2510DPC44G, Android 17 | `adb-3dbf6780-Qh1uvQ._adb-tls-connect._tcp` (Wi-Fi) |

- Both USB ports hold the cable, so adb runs over Wi-Fi only.
- Phone 2 refuses `wm size`. A debug build of Relay Display reports another screen size instead:
  `adb -s <phone2> shell am start -n com.shilapi.relaydisplay/.DisplayActivity --ei test_width 1280 --ei test_height 590`
  (`0` and `0` clear it; it applies to the next source).
- Reinstalling Relay Display can make phone 1's accessory hang; let phone 1 leave the bus:
  `adb -s <phone1> shell "su -c 'setprop sys.usb.config none; sleep 1; setprop sys.usb.config mtp,adb'"`
  (`adb` alone changes phone 1's USB identity and asks for permission again).
- Phone 2 cannot inject keys (`input keyevent` is refused): Back and touches need a person.
- Logs: `adb logcat -s RelayDisplay`, `-s RelayHub`, `-s DiPlayRelay`, or the session files.
