# Phone relay: status

Shared by the repos of the phone relay. Keep the copies in Phone-Relay and DiPlay
(`docs/PHONE_RELAY_STATUS.md`) the same, and update them at the end of every work session.
The design and the measurements are in DiPlay's `docs/PHONE_RELAY.md`.

Last update: 2026-12-27 (YouTube as a source, on the branch `youtube-source`; slow local socket fixed).

## What runs today

CarPlay from DiPlay on phone 1 shows and plays on phone 2, which stands in for the head unit, over
one USB cable (Android Open Accessory).

```
iPhone ─BT+Wi-Fi─► DiPlay (source) ─local socket─► Relay Hub ══USB AOA══► Relay Display (head unit)
```

| Part | Repo, module | State |
|---|---|---|
| Relay protocol library | `relay` in all three repos | Channel frames, control and session messages (video, PCM audio, ducking, touch, keys, keyframe request, appearance), `SessionSender` with control > audio > video priority. Unit tests pass. |
| Relay Hub | Phone-Relay `relay-hub` | Accessory link, lists source apps, binds the one the head unit picks, forwards bytes. Status screen (car screen, app on it, installed apps), Log panel, one log file per connection. |
| Relay demo source | Phone-Relay `relay-demo` | Test source of the control path only: hello, screen size, a status line "demo tick N" each second and a test payload. It sends no video or audio, so the head unit shows only its status screen. |
| Relay Display | Phone-Relay `relay-display` | Foreground service holds the link. Full-screen video with a low-latency decoder, audio per kind with ducking, touch and media keys to the source. Home screen with the phone's state and the source apps; Back while a source plays opens it as a menu to switch or stop the source. Log panel, one log file per connection. Waits up to 60 s for the hub's first answer (the phone's USB dialog for Relay Hub) and says so on the home screen; 5 s link timeout after that. Exit button stops the service and closes the app. |
| DiPlay source | DiPlay `common/.../xcertplay/relay/` | `RelaySourceService`: CarPlay over WIRELESS for the head unit, video passed through, audio decoded to PCM on the phone, touch and keys to the CarPlay controller. |
| Android Auto source | open-headunit `relay/` (copy of the library) and `app/.../openheadunit/relay/` | `RelaySourceService`: starts the app's normal Android Auto connection with no projection screen, passes the main video's H.264/H.265 through and the PCM audio, turns the head unit's touch and keys into Android Auto input. Builds, lint and unit tests pass; **not run on the phones yet**. |
| YouTube source | Phone-Relay `relay-youtube` (branch `youtube-source`) | `YouTubeSourceService` starts a root process that shows the phone's YouTube app on a display of its own and sends its picture (H.264) and sound; touch and keys go back to the app. Runs with Relay Display for Windows; not tried on Relay Display for Android. |

Confirmed on the two phones: video, touch, music, Relay Display in the background and back (picture
returns in about 0.2 s), one USB permission dialog, the new Relay Hub screen, switching sources
from the head unit's menu (DiPlay ⇄ Relay demo and back; CarPlay comes back).

Upstream merge 2026-12-24 (DiPlay 0.2.23, open-headunit main; tests only, not run on the phones):
- open-headunit now tells the Android Auto phone to pause when another app takes the source phone's audio focus,
  and gives up video focus when the driver leaves Android Auto. Both are off while a relay session runs: the
  sound and the picture are on the head unit.
- DiPlay's two new experimental connection options (offer every address, limit control connections) also apply
  to a relay session. Both are off by default.
- The rule for later merges, relay first and ask when unsure, is in the `AGENTS.md` of DiPlay and open-headunit.

Findings 2026-12-20 (A37f Android 5.1, Samsung A10 Android 11 as head unit; CPH1912 as phone 1):
- Reinstalling Relay Hub (debug -> release signed with the WifiShare key) drops the phone's "use by default"
  choice, so the USB dialog for Relay Hub shows again. Relay Display used to give up after 5 s while it was open.
- OPPO/ColorOS phones come up in a "midi" charging config (USB audio class 1, subclass 3). `usb_device_filter.xml`
  matched only class 6 and 255, so Relay Display was not started on plug-in. MIDI was added on 2026-12-24.
- A37f at 8-15 % battery gives weak OTG power: the phone read 4.47 V, was seen as a charger, and
  enumeration failed with -71.

Findings 2026-12-21 (Android Auto from open-headunit; Android Auto ran on phone 2, the head unit stand-in):
- Android Auto on the same phone as Relay Display routes all media of that phone, Relay Display's AudioTrack
  included, to Remote Submix: no sound, and the sound loops back into Android Auto. A test setup problem; on the
  real head unit Android Auto runs on another phone. Use a third phone for Android Auto to hear it.
- Switching back to Android Auto from the head unit's menu showed nothing: the relay ends the Android Auto session
  as a user exit, so open-headunit stopped looking for the phone, and `ACTION_START_WIRELESS` was refused as
  "already initialized". `RelaySourceService` now sends `ACTION_START_WIRELESS_SCAN` (clears the user exit,
  re-arms, looks for the phone). Built and installed; not yet confirmed on the phones.
- open-headunit's projection screen on phone 1 stayed on "Android Auto is starting" and asked for a keyframe
  every 1.5 s, since the picture goes to the relay. It now closes itself with a toast while a relay session runs.
- Android Auto came from a third phone (Samsung A10, 192.168.1.187) running Android Auto's head unit server.
  Relay Display auto-started Android Auto and the driver tapped it again 2 s later; the restart cut the
  Android Auto session in its handshake, and the head unit server then stopped accepting connections
  (open-headunit: `peer_silent`; the server's accept queue full). Restart the head unit server on that phone.
  Relay Display now ignores a tap on the source that is still starting (a tap while it plays still resumes it).
- No sound from Android Auto on the A10 in one session, sound in another: the 13:29 session ran PCM, the 13:52
  session AAC. open-headunit's 2.4 GHz cap (`NarrowBandProfilePolicy`) can announce AAC even with Use AAC Audio
  off, and the relay drops AAC. `ServiceDiscoveryResponse.announcesAac` now returns false while a relay session runs.
- Relay Hub no longer keeps phone 1's screen on: a partial wake lock keeps it forwarding with the screen off
  (`FLAG_KEEP_SCREEN_ON` removed from its screen). Not yet tried with the screen off; watch the source's Wi-Fi.

Wi-Fi link (2026-12-21): the head unit's menu now sets how the source phone and the car phone (the one running Android Auto or
CarPlay) share a network: shared Wi-Fi, the car phone's hotspot, or the hotspot of the phone that runs the source app.
New session messages `WifiConfig` (source -> head unit: offered links, current link, links that need a name and password,
stored name) and `SetWifiMode` (head unit -> source: link, name, password; blank keeps what is stored). The source stores
the choice in its own settings and starts again. open-headunit: `RelayWifiMode` maps to `HeadunitServerNetwork` (Auto) or
`HelperStrategy` (Helper); other wireless modes offer nothing; only the source hotspot takes a name and password
(`hotspotSsid`, `hotspotPassword`). DiPlay: `RelayWifiMode` maps to `WirelessHotspotMode` (source hotspot = MANUAL; shared
Wi-Fi and car phone hotspot both = EXISTING_WIFI, DiPlay runs them the same way), name and password go to the manual hotspot
or existing Wi-Fi settings. Relay Display keeps the last 5 networks typed (name and password, private preferences) as
quick picks. Unit tests, build and lint pass; **not run on the phones yet**.

Findings 2026-12-21 (evening, DiPlay stopped connecting): the hub's session with the head unit was made again (21:02:20) while Relay Display kept
its old one, so no hello was sent on the new session; the hub had no source and dropped every command ("frame for channel 2 with no running
source"), and Relay Display still showed DiPlay as starting and ignored taps on it. Fix: the hub sends its source list on its own when no hello
arrives within 3 s, and Relay Display clears the source it shows as active when a hub hello arrives. Installed on both phones; the phone shows the
USB dialog for Relay Hub again after the reinstall (tick "Use by default"). Not yet confirmed that the link recovers by itself.
Also: DiPlay in the source-hotspot mode (MANUAL) needs the phone's hotspot turned on by hand and its name and password entered; until then it
reports "The car hotspot is off". With shared Wi-Fi the iPhone's link to the router showed 72 ms average ping (3 ms min, 208 ms max), and
the CarPlay control socket was closed by the iPhone 4-7 s into each session.

Findings 2026-12-23 (PC as head unit, HUC-Win): after a gap of just over 5 s the hub ended its session and stopped its service. Android sent no
new "accessory attached" intent when the PC made the link again, and bringing Relay Hub's open screen back did not start the service either, so the PC
waited until Relay Hub was killed and opened. Relay Hub's service now stays up when a link ends and opens the next one itself (`ReconnectPolicy`:
0.5 s, then up to 4 s between attempts; no limit while a head unit is attached, 10 minutes without one). Its "Disconnect from
the car screen" button was removed on 2026-12-24. A link that has not heard the head unit yet waits 15 s instead of 5, gets no log file and does not show as connected; USB is reset at
most once until the head unit is heard again. Unit tests, build and lint pass; **not run on the phones yet**.

Findings 2026-12-23 (phone moved from the PC to phone 2, no connection): the new reconnect opened the link again 0.5 s after the cable was pulled, while
Android still listed the accessory (it does for about 1 s), and the detach news was ignored because the link was new. That read then waits in the
kernel (`acc_read`) even after its file is closed and keeps `/dev/usb_accessory` busy, so Android logs "could not open /dev/usb_accessory" and
ignores every request to switch to accessory mode until Relay Hub's process ends. Relay Hub now waits 2.5 s after a link ends (not when Android
announces a head unit), acts on the detach when no accessory is listed any more, does not trust a listed accessory when the `USB_STATE` broadcast shows
another mode or no cable (`UsbMode`; seen after `setprop sys.usb.config`), and as a last resort ends its own process when the old read is still
stuck after 3 s with no head unit attached. Relay Display asks a phone that did not switch again, every 5 s, up to 6 times.
Unit tests, build and lint pass. CarPlay came back on phone 2 with the first version of this fix; **pulling the cable has not been tried yet
with the final one** (the one with `UsbMode`).

## Lost connections (2026-12-24)

Relay Display and Relay Hub are started once and must never need a restart. Lessons from open-headunit: read errors are noise for
a while, never rely on attach news alone, give each attempt more time instead of giving up, and keep the session for a grace time.

| What happens | What each side does |
|---|---|
| Noise: a USB read fails | Read again every 20 ms for 1 s (`RetryingRead`) |
| Noise: bytes lost or damaged | Skip to the next frame header (`ChannelFrameReader`); a message nobody can read is dropped, the link stays |
| A write hangs | Each side writes on its own thread (`LinkSender`), pings first; a write waits 2 s at most |
| Nothing arrives for 5 s | Link closed and opened again, also while a write or `close` hangs in the kernel |
| Back within 45 s | The hub keeps the source running (`SourceRunner.park`), replays its state on the new link and asks for a keyframe (`SourceRelay`). The head unit shows "Connecting to the phone again" |
| Away for longer | The hub stops the source, also one that died and was started again meanwhile; the head unit shows "Connect the phone". Both go on looking: the head unit every 1.5 s, the hub ever more slowly, and when USB changes |
| The phone ignores the switch, or the hub never answers | `PhoneLinkPolicy`: 4 s to 30 s between switches, 0.5 s to 15 s between links, every fourth try is a USB reset (not on Windows) |
| Another device on the bus | `PhoneFilter`: phones by vendor and interfaces (MTP, adb, tethering, MIDI while charging); sticks, cameras and hubs are never asked |
| The source app dies, or its session fails | Started again after 1, 3 and 8 s, then reported as failed with the source's last error. Only a session that ends on purpose says End (`SessionSender.finish`). The head unit resets its players, ducking included, at every start |
| The driver wants to disconnect | Pull the cable: there is no button, because the head unit would switch the phone back within seconds |
| Apps with different protocol versions | Nothing starts; the head unit and the hub's log say to update. Raise `RelayProtocol.VERSION` only for a change an older peer cannot ignore |
| The driver stopped the source | It does not come back with the link |
| The hub binds a source again while its last session closes | The new session waits up to 5 s for its turn |
| The iPhone goes | DiPlay starts CarPlay again after 3 s, up to 15 s apart while it keeps failing; an attempt stuck for 120 s is started again |
| The Android Auto phone goes | open-headunit looks for it by itself; a relayed session looks again after 45 s, then up to every 3 minutes (Auto and Helper mode) |
| A thread crashes | Logged; the app goes on (`CrashGuard`, `guarded` in HUC-Win). A crash of Android's main thread still ends the app |
| Decoder shows nothing for 3 s, audio output lost | Opened again |

Simulated with links in memory: `LinkDropoutTest` (hub), `DisplaySessionTest`, `PhoneLinkPolicyTest`, `PhoneFilterTest` (head unit),
`tests/relay.rs` and `src/policy.rs` (HUC-Win). **Not run on the phones yet**: USB reset, real cable pulls, decoder and audio recovery,
and the timing of the Wi-Fi side can only be tried there.

DiPlay needs one more permission for this, `WAKE_LOCK` (no prompt), to keep the phone's Wi-Fi awake with its screen off.

## USB device list (2026-12-24)

The USB button on Relay Display's home screen lists every device on the bus, with a button to enable or disable it (`UsbListView`, after
open-headunit's USB list). Phones are enabled and other devices disabled until the driver chooses (`UsbChoices`, stored by manufacturer and
product name, by ids without one). A disabled device is never asked for permission or switched, and disabling the linked phone ends its link.
A refused permission is asked for again only after the phone is plugged in again, or disabled and enabled.
Unit tests, build and lint pass; **not run on the phones yet**.

## Home button (2026-12-24)

Relay Display (`HomeButton`) and HUC-Win (`Window::home_button`) show a faint round button over the playing source. A tap opens the
head unit's home screen as a menu, like Back or Esc; a drag moves the button. The place is stored as a share of the free space, so it
holds on another screen size. Touches that start on the button do not go to the source.

## Wi-Fi and hotspot of the source phone (2026-12-24)

When the driver applies a Wi-Fi link on the head unit, Relay Hub first switches its own phone (`AndroidPhoneNetwork`, `WifiLinkSwitcher`),
then passes `SetWifiMode` on, so the source app starts again on a network that is already there. The source apps and the head units did not change.

| Link | What Relay Hub does |
|---|---|
| Shared Wi-Fi, hotspot of the AA/CarPlay phone | Hotspot off, Wi-Fi on, joins the network typed in on the head unit |
| Hotspot of Relay Hub | Wi-Fi off, hotspot on with the name and password set on the phone |

- What is already so is left alone. A newer choice replaces one that is still being carried out.
- The hub offers name and password fields for every link (it rewrites the source's `WifiConfig`) and keeps them in its private preferences.
  Without a password it uses the network saved on the phone; a saved network cannot be changed by the hub, so its saved password is used.
- The request to join is made again every 3 s until the phone signs in. On 2026-12-24 the CPH1912 forgot one made 0.1 s after Wi-Fi came on
  ("sup state UninitializedState"), never tried to join, and the driver was told after 20 s that the network could not be joined.
- While the phone changes its network the source's own statuses are held back: it only sees its link break ("The car hotspot is off").
- Errors go to the head unit as a source status and stay there until the source runs: network not saved on the phone, network that cannot be
  joined (20 s), Wi-Fi or hotspot that does not switch, missing permission.
- Root first, then the app's own request: ColorOS 5 holds an app's request to turn on Wi-Fi for 10 s and refuses it. The hotspot needs "modify
  system settings", which the hub gives itself with root; without root its screen shows an Allow button. No app can start the hotspot on
  Android 11 and later, and Android 10 is untested: the driver is told to do it by hand.

Tried on the CPH1912 (Android 8.1, root) by calling the switch directly: hotspot to saved Wi-Fi, back in about 2 s, unsaved network,
saved network that is away. **Not tried yet**: the choice made on a head unit, a network with a typed-in password, a phone without root.

## Home screen while a source runs (2026-12-24)

- A home screen the driver opened over the picture, or whose Wi-Fi settings the driver touched, stays until the driver closes it or picks an
  app. It used to close by itself: applying a Wi-Fi link made the source connect again, and the picture that came back covered the settings.
  Only a phone that left closes it, so that the next one starts with its picture.
- The app's card and the line under it tell whether the source has its Android Auto or CarPlay phone. That comes from the source's own status
  (`RUNNING` once the session is up), not from the picture, which can still stand after the phone has gone.

## Phone state on the head unit (2026-12-24)

Relay Hub tells the head unit its phone's name and network (`ControlMessage.PhoneState`, control message 9): hotspot, Wi-Fi with its name,
connecting, not connected or off. It looks once a second on its own thread and sends the state after the hello and at every change. An older
head unit ignores the message and an older hub does not send it, so the protocol version stays 1.

- The home screens of Relay Display and HUC-Win have three parts: the phone with Relay Hub, the source apps, and the Wi-Fi settings in plain colours.
- When the phone is on another network than the Wi-Fi settings say, the settings ask the driver to apply them again (`PhoneNetworkCheck`,
  `PhoneState::differs`). Not while the phone is connecting, nor for 45 s after the driver applied a link.
- The message also carries the name and password of the phone's own hotspot (`HotspotConfig`), read at the first look and each time the hotspot
  comes on. Up to Android 7 Android tells them; later the hub reads Android's file as root (`softap.conf`, XML from Android 11 on), so without
  root they stay unknown. The head unit shows them while the hotspot is on. For "Hotspot of Relay Hub" it shows them instead of the fields and
  sends them to the source, because only the phone can change them; while they are unknown they are typed in as before.
- Each source app keeps the network it used last on each kind of link: `WifiMemory` on Relay Display, `Settings::link_wifi` in HUC-Win (password
  encrypted), and `AndroidPhoneNetwork` for a blank name or password. Choosing a link fills it in; the driver can take a recent network or a new
  one. It is kept when applied.
- Android 10 and later may hide the network's name from the hub, which has no location permission. The head unit then shows only
  "Wi-Fi connected", and a wrong network name is not noticed.

**Not tried yet** on a head unit or a phone; only the unit tests ran. Reading ColorOS's hotspot file is a guess from AOSP's format.

## Audio stutter (2026-12-24, measured, not fixed)

Android Auto phone (Xiaomi, `QuocKien_2`, -65 dBm) -> open-headunit and Relay Hub (CPH1912, `QuocKien`) -> USB ->
HUC-Win. The stutter comes from the Wi-Fi leg.

- open-headunit: audio arrives up to 160-440 ms late while the source timestamps stay regular (at most 47 ms apart).
- USB leg is fine: ping round trip below 7 ms, slowest write below 6 ms.
- CPH1912 screen off: pings to the router reach 204 ms (22 of 449 above 50 ms); screen on: at most 21 ms. Wi-Fi power
  save, in spite of open-headunit's high-performance Wi-Fi lock. One 90 s run each.
- Pings to the Android Auto phone stay slow with the screen on (72 of 449 above 50 ms): its own link also adds delay.
- Both head units start a stream with only 80 ms buffered (`PREBUFFER`, `PREBUFFER_MS`).

## Audio buffer and new name (2026-12-24)

- HUC-Win is now **Relay Display for Windows** (folder and GitHub repo `Relay-Display-Windows`).
  Older sections use the old name. It moves its old settings and log folders to the new name.
- Both head units gather 200 ms of sound by default (was 80 ms), set on the home screen from 80 to 600 ms, next to
  the Wi-Fi settings. Auto mode raises the buffer after a dropout and lowers it after 30 s with sound to spare
  (`BufferControl.kt`, `buffer.rs`). Each dropout is logged.
- Unit tests pass; **not run on the phones or with a phone on the PC yet**, and the new layout has not been looked at.
- Occasional crackling reported on the PC: not diagnosed yet. Match the time of a crackle with the dropout lines.

## YouTube source (2026-12-27)

YouTube app (CPH1912, Android 8.1, root) -> `relay-youtube` -> Relay Hub -> USB -> Relay Display for Windows.
The hub and the head units needed no change.

- `MirrorServer` runs as root through `su` and `app_process`: a virtual display (at most 1280 x 720, 480 dp on the short
  side), H.264 at 30 fps and 8 Mbit/s, sound from `REMOTE_SUBMIX`. The phone's panel is off meanwhile. The encoder cannot
  be left out: 720p30 is about 330 Mbit/s uncompressed.
- Touch on Android 8 and 9: a one-finger touchscreen made with `/dev/uhid` and tied to the display. Android 10 and later
  get injected events; that path has not been run.
- From 600 dp on YouTube uses its tablet layout, whose player stays black on this display.
- YouTube ignores a tap on the video there, so `PlayerTaps` presses Enter until the controls are there. It presses Page
  down first, because Android keeps the first key after a touch for itself.
- Controls shown by a key do not hide by themselves. A pressed button starts YouTube's own three seconds, so `PlayerTaps`
  presses the clock twice (time left and back again); not in live videos. Built and unit tested; pressed by hand over adb
  it worked, the app's own version has not been run on the phone.
- YouTube's back button next to the title returns to the page before the video (tried with search results), with the video
  in the mini player. It gets the finger alone; the app used to open the home page on top. The "exit full screen" button
  does nothing. Back and Home still open the home page.
- **Open: a tap beside the buttons does not hide the controls at once.** Enter, other keys, the full-screen button, the
  panels and the time bar were tried; none does it. The likely cause of this and of the black tablet player: Android 8.1
  reports stable insets as large as the display. Untested idea: `wm overscan` on that display.
- `AppScreen` reads the state from Android's dump of YouTube's views by their names, so a YouTube update can break it;
  touches still reach the app then. Known good: YouTube 20.26.40. The tool `dumpsys` prints nothing for root on this
  phone; the activity service itself answers.
- Something else opened on the phone takes the focus and YouTube stops reacting; the next tap on the head unit gives it back.
- **Fixed: slow local socket.** `LocalSocket.flush()` sleeps 10 ms on Android, so a source could send only about 95
  messages a second: the picture stood still and 7 % of the sound was missing. `LocalSocketLink` no longer flushes, in all
  three repos. DiPlay and open-headunit had the same limit; whether it caused their stutter has not been measured, and
  the apps on the phone still have the old library.
- Measured before the control changes: 29.9 fps shown, 10.2 Mbit/s, nothing dropped, sound complete.
- Control checked over adb: controls, mini player and back to full size, "More videos" and picking one, Back, and focus
  taken by the phone. A long run was stopped after two minutes: no dropped frame and full sound in its first minute.
- Reported by the driver: a jerk when making the video small. A test script was opening videos at the same time; alone
  the change is one cut, with the mini player gone for 4 frames. To be confirmed by hand.
- One YouTube, one session: a second mirror process (as in a test over adb) takes the app away and leaves the first
  display black until the next tap or Home.
- Sound came from the phone's speaker after a second mirror had run: when one recorder of `REMOTE_SUBMIX` stops, Android
  takes the route away from the others, which then record silence. `MediaSound` checks the route once a second and records
  again. The recovery itself has not been tried yet.
- Keyboard: Android 8 and 9 show theirs only on the phone's screen, so `Keyboard` draws one in a window on YouTube's
  display. It travels in the video; the head units needed no change. It comes up when Android's input method service says a
  keyboard is up for YouTube (looked at after each tap or key). Vietnamese by Telex, no capitals. Text is pasted and the
  clipboard put back afterwards, because Gboard adds its own Vietnamese marks to key events. Typing, deleting and searching
  worked on Relay Display for Windows.
- Not checked: lips against voice (the picture is held back 200 ms, the head unit's automatic buffer can be longer),
  pulling the cable while it plays.

## Launcher look of the head unit (2026-12-27)

- Relay Display for Windows has a new look, as a car launcher: three tabs: home (cards with the clock and phone, the
  car with what runs, shortcuts, apps), screen (the source over the whole window, or what the app waits
  for) and settings (display, Wi-Fi, sound, system). See "Pages" in its README.
- The display mode "simple" has what the app had before. "Advanced" (GPS speed and more) is listed but not made yet.
- Relay Display for Android keeps its old look until the user asks for the move. The picture of the car needs its credit there too.
- UI tests pass; the user has not tried it in the car yet.

## In progress

- YouTube source, paused on 2026-12-27: try the new control behaviour on Relay Display for Windows (controls come up fast
  and hide by themselves, the back button returns to the search), then try Relay Display for Android.
- Decide whether the YouTube source moves into Relay Hub (one app and one root grant fewer; the hub then does more than
  forward bytes).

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
6. Run open-headunit as the second source on the two phones (Android Auto phone -> phone 1 -> head unit): check the
   connection mode it arms (wireless, Nearby, USB host), the picture size (the head unit's screen decides the
   resolution Android Auto offers), keyframes after the head unit's decoder restarts (Android Auto cannot be asked
   for one; the source nudges and then cycles the video focus), touch mapping, and PCM audio kinds and ducking.
   The head unit's source bar (CarPlay | Android Auto) comes from `HUB_HELLO`; check it lists both.

## Rules for the next sessions

- **The head unit runs Android 6 to 10.** Optimize and test for those versions, not for the test
  phone. `relay-display` and `relay` have minSdk 19 so that the app also runs on Android 4.4 head units;
  keep the Android 6+ paths as the tuned ones and give older versions a plain fallback. No AndroidX
  or other dependencies in `relay-display`. Guard newer APIs with a version check; `lintDebug` of both
  `relay-display` and `relay` must pass (it catches `NewApi`). Phone 2 numbers (for example decode time) do not
  hold for the head unit.
- **`relay` is one library in three repos.** Change Phone-Relay, DiPlay and open-headunit together
  and check that they match (`diff -r Phone-Relay/relay/src DiPlay/relay/src` and the same against
  `open-headunit/relay/src`).
- **USB only** between phone and head unit; no network.
- **The hub only forwards bytes**, except the Wi-Fi link, for which it switches the phone. Anything else that depends on the source (CarPlay, Android Auto) lives in
  the source app, so a new source needs no hub change.
- **open-headunit changes stay small** too: new code in `app/.../openheadunit/relay/`, and a few one-line hooks that ask
  `RelayBridge.isActive` (screen geometry, main video lane, audio lane and codec, video-focus grant, projection raise).
  Outside a relay session `isActive` is false and nothing changes.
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

## NewTube source, and ending apps that are not shown (2026-12-28)

NewTube (`NewTube`, branch `phone-relay` of a local clone, not pushed) sends its own display and sound to Relay Hub.

- Relay Hub ends a source app 2 s after another one is picked or it is stopped (`SourceHost.quit`): `am force-stop` as root,
  else `killBackgroundProcesses`. Not when the link only drops, and not when the same app is opened again in the meantime.
- `ControlMessage.PhoneState` ends with the phone's Bluetooth name. It is optional, so older hubs and head units still work.
  From Android 12 on the hub asks for the Bluetooth permission.
- A hub that goes on with a running source asks it for a keyframe. An encoder makes one only of a new picture, so NewTube
  draws its page again then; without that a page that stood still stayed black after the head unit restarted.
- Android 9 clears the token of a dialog whose attributes change after it opened, as NewTube's menus over the full-screen player do.
  `RelayInput` then finds the dialog's activity by its context.
- Relay Display for Windows speaks Vietnamese whatever the language of Windows is, and shows DiPlay as "CarPlay".
  Relay Display for Android does so too.

## The phone's screen as a source, and Relay Media (2026-12-28)

Relay Hub is a source itself: `relay-hub/.../mirror/` shows the whole screen of the phone on the head unit and puts its touches
and keys into the phone. It is the one source that is not an app of its own, because it needs the root right the hub already has.

- `MirrorService` joins the hub like any source and starts two processes with `app_process`: `MirrorServer` as the shell user
  (picture, touches, keys) and `SoundServer` as root (what the phone plays, which is then silent itself). They speak
  `SessionMessage`s over their standard input and output and end when it closes.
- The picture has the head unit's shape, up to 1920x1080, with the phone's screen in the middle; it follows a turn of the phone.
  The phone's screen stays on, dimmed; a touch wakes it when it was switched off. Pages that forbid screenshots stay black.
- When the source is left, a player that still plays is paused, so that it does not go on aloud on the phone.
- `AndroidSourceHost.quit` skips the hub's own package: a force-stop would end the hub.
- Without root it ends with a message that says so. A way without root (MediaProjection and an accessibility service) is not written.
- Tested on phone 1 (Android 8.1) with Relay Display for Windows: 1080p30 video at 30 frames a second, none dropped, sound,
  touch, turning, screen off, leaving, and going on after the head unit restarts. Not tested: other Android versions (from 14 on
  another system call makes the picture), Relay Display for Android, sound and picture by ear, phone calls.

Relay Media (`Relay-Media`, local repository, no remote) plays the music and videos of one chosen folder each; see its README.

## Launcher look of Relay Display for Android (2026-12-28)

The launcher of Relay Display for Windows, drawn with plain Android views (`relay-display/.../ui/`): home, screen and settings
(display, Wi-Fi, sound, USB, system), CarPlay as DiPlay's name, always Vietnamese, home and back buttons over the source.

- Flat translucent colours stand in for the glass and its shadows. The pictures and icon fonts are those of the Windows app;
  the credits are in Settings > System and must stay.
- Android 6 emulator, 1280x720: the APK grew from 1.97 to 2.00 MB. The home page takes 15 MB (PSS, before: 10 MB); after all
  pages were opened about 18 MB while a source plays, its pictures let go of, and no more after six rounds. No frames while it stands still.
- A view over the video that is moved with `x`/`y` must call `requestTransparentRegion`, or Android 6 does not show it at its new place.
- `adb shell am broadcast -n com.shilapi.relaydisplay/.DemoReceiver --es state <none|lost|allow|connected|starting|waiting|error|failed|newtube|playing>`
  shows a made-up state in debug builds.
- Tested on the emulator only, with made-up states, at 800x480, 1024x600 and 1280x720. Not tested yet: with a phone and real
  video, on the head unit, on Android 4.4.

## Google Maps, music behind the phone's screen, and the phone's Wi-Fi (2026-12-28)

**Google Maps as a source.** `MapsService` is a `MirrorService` whose manifest entry names the app to show (`com.shilapi.relayhub.APP`).

- `CarShape` gives the phone's own screen the head unit's shape as root (`wm size`, `wm density`, rotation) and opens the app; it
  also turns the hardware overlays off, without which the MediaTek phone mirrors a small picture. The commands that undo it
  are stored first, and run when the source is left or, after a crash, when the hub starts.
- Home, or Back on the first page, opens the app again. Leaving the source ends the app.
- Another app needs a service class, a manifest entry and a `<package>` query.

**Music behind.** Relay Media and NewTube go on playing while the head unit shows the phone's screen or Maps
(`SourceHost.playsBehind`, list in `AndroidSourceHost.PLAYERS`). DiPlay and open-headunit always run alone.

- `SourceRunner` keeps the player in `behind`. `SourceRelay.attachSound` sends only its sound, in the session of the source in
  front, with 64 added to the stream numbers; the head units mix it like any stream and needed no change.
- The play, pause, next and previous keys are the player's, unless only the source in front makes a sound.
- Picking the player again shows it at once. Picking another source, Stop, or a head unit that stays away ends both. A player
  that dies behind only falls silent.
- The player stops encoding its picture behind: the hub tells it with `SessionMessage.Picture` (17). It still draws the picture,
  so that its page or video goes on as if it were seen. An older player ignores the message, and the hub drops its picture.
  Measured on phone 1 with Relay Media behind Maps: 0 fps and all of the sound, and the picture is back at once with the screen.
- `ControlMessage.PlaysBehind` (13, hub to head unit: the source behind, or blank) and `StopOne` (14, head unit to hub: a source)
  let the driver stop one of the two. When the one in front is stopped, the player gets the screen. Relay Display for Windows
  then shows a stop button for each; Relay Display for Android still has one button that stops both. Older sides ignore the messages.
  Tested on phone 1 with Maps over Relay Media: each of the two stopped, the other went on.

**The phone's Wi-Fi.** Settings > Wi-Fi of both head units has a form for another network while the source has no Wi-Fi link of
its own (DiPlay and open-headunit keep their form).

- `ControlMessage.JoinWifi` (10, head unit to hub: name, password; blank uses what the phone saved) and `WifiNetworks` (11, hub to
  head unit: saved names, last problem). Older sides ignore them. From Android 10 on the phone does not tell the saved names.
- When the phone cannot join, it goes back to the network it was on and the form says why. The form also says when the phone is there.

Tested on phone 1 with Relay Display for Windows: Maps with touch, the phone's shape back after leaving and after the hub was
replaced while Maps ran; Relay Media playing on through phone screen, Maps and back; Android Auto ending both; a saved network
out of range (error after 21 s, back on the old one); a
new network with a typed-in password (4 s). Not tested on a phone: NewTube behind, the play keys, voice guidance over music, Back and Home in Maps, Relay Display for Android.

**Home page and Wi-Fi notice of both head units.**

- The apps come as Android Auto, CarPlay (DiPlay), YouTube (NewTube), Relay Media, then the rest in the hub's order
  (`SourceOrder` on Android, `FIRST` in `session.rs` on Windows).
- While no app is open, its settings card is hidden and the apps have the whole row.
- The notice about another network names the one the phone is on and the one the app is set up for. What is picked in the form
  counts only once it is applied.
- Relay Display for Android was looked at on the emulator with made-up states only (`DemoReceiver`, now with `--es wifi <name>`).

**Relay Display for Android, brought closer to the Windows one.**

- An app picked on the home page leaves that page up until its picture comes, also when it takes over from a playing one.
- The head unit's change to night or day goes to the running source at once (`Appearance`, from `RelayDisplayService`).
- `CarKeys`: arrows, Enter, Delete, page up/down and the letters of the Windows app go to the source while its picture is in
  front. In the launcher they stay with the launcher. All play buttons work in both; stop is sent as pause, fast forward and
  rewind as next and previous.
- `MediaButtons`: a media session takes the play buttons while another app is in front (Android 5 and later), only while a source
  runs. Each button is logged ("button:", "media button:"), to find out what a steering wheel sends.
- The Wi-Fi settings show the app's picture.
- Looked at on the Android 6 emulator with made-up states: what the buttons mean was seen in the log, not at a source. There the
  system also opens Google's voice search on the voice key, over this app.
- The picture still fills the screen, on purpose. On a screen wider than 16:9, Android Auto (open-headunit, picture fit "fill",
  the default) sends a 16:9 picture drawn narrower and counts on the stretch; the other sources send the screen's shape. So black
  bars, as Relay Display for Windows has them, make Android Auto look narrow there. Read from the code, not seen on such a screen.
- Open, also from the code only: on a screen narrower than 16:9 (1024x600, 1024x768) Android Auto keeps margins free inside its
  picture, and neither head unit cuts them off. The relay does not tell the head unit about them.

## 2026-12-28: `ControlMessage.KeepScreenOn`

The `relay` library has a new message between Relay Hub and the head unit. DiPlay does not use it; see Phone-Relay `docs/STATUS.md`.

## 2026-12-28: the song that plays

While the head unit asks for it (`SessionMessage.NowPlayingWanted`, only in its advanced mode), `RelayCarPlay` sends title, artist,
cover and play or pause of CarPlay (`NowPlaying`, `NowPlayingArt`). Without that it does not listen for songs. Not tried with an
iPhone yet; see Phone-Relay `docs/STATUS.md`.
