# Dongle CarPlay Integration — Test State

> Tài liệu mới nhất: [dongle/PROTOCOL.md](dongle/PROTOCOL.md) (giao thức) và [dongle/TESTING.md](dongle/TESTING.md) (máy, script, quá trình test).
> Phần dưới là ghi chép cũ, giữ lại để tham khảo (nhắc tới `g3` đã đổi thành `g2`).

## What works (proven in logs)

1. **USB role switch (0x51)** — dongle accepts, dwc3 switches to device mode
2. **FunctionFS gadget (g3)** — dongle enumerates iAP2 + NCM interfaces
3. **iAP2 link** — using `openWireless()` (dongle initiates SYN), link ready in ~0.6s
4. **Identification** — dongle sends StartIdentification (0x1D00), we reply with IdentificationInformation, dongle accepts (0x1D02)
5. **MFi authentication** — full handshake in ~0.2s: certificate → challenge → signature → AuthenticationSucceeded (0xAA05)
6. **Power + Subscriptions** — PowerSourceUpdate (500mA) + 5 subscription frames sent and accepted
7. **CarPlayAvailability (0x4300)** — dongle sends `wiredAvailable=true` with USB identifier `18091ea76865b5e827a9e6d2ef62d69222a93e99`
8. **CarPlayStartSession (0x4301)** — sent with `fe80::2`, port 7000, Ed25519 pubkey, sourceVersion `950.7.1`
9. **iPhone responds** — NowPlayingUpdate (0x5001), RouteGuidanceUpdate (0x5201), PowerUpdate (0xAE01) arrive immediately

## 2026-12-15: video from the real iPhone

The whole chain works on the rooted Xiaomi (Android 17): iAP2 and MFi through the dongle, AirPlay on the gadget's NCM link, and the iPhone's CarPlay picture on the phone screen.
Run one attempt with `dongle/run.sh <log-dir>`.

What blocked it, and the fix:

| Symptom | Cause | Fix |
|---|---|---|
| iAP2 never gets SYN | The installed app's `CarPlayHostActivity` started on USB attach and took the dongle | `su -c "pm disable com.shihab.diplay.hudtest/com.shilapi.xcertplay.CarPlayHostActivity"` |
| `mkdir g3: Out of memory` | Xiaomi's gadget driver cannot recreate a removed gadget until reboot | Use the empty gadget `g2`; never `rmdir` it |
| `cpbridge` stops right after start | `system()` interrupted the FunctionFS read (`EINTR`) | Retry on `EINTR` |
| AirPlay bind fails `EADDRNOTAVAIL` | The kernel drops `fe80::2` when the NCM link comes up | `keep_addr_on_down` and re-add the address |
| TCP SYN gets no SYN-ACK | netd keeps the route of `usb0` in table 1000+ifindex | `ip -6 rule add oif usb0 lookup <1000+ifindex>` |
| Session ends after a few seconds | The dongle closes the screen stream, then sends TEARDOWN, and keeps the session | `CarPlayMediaEngine` waits 1 s for TEARDOWN before it closes the session |
| `pkill cpbridge` hangs | SIGTERM leaves FunctionFS unbind stuck | `pkill -9` |
| No audio stream while music plays | The dongle opened none with 48 kHz and no microphone offered | The test activity offers 44.1 kHz and a microphone |

The dongle first shows its own waiting screen, then sets up a second screen stream with the iPhone's CarPlay.

Video and touch work, and the music stream plays on the phone. Not tested yet: microphone, calls, Siri, reconnect, and the Camry TS8 (not rooted, so this gadget path cannot run there).

## Architecture

```
iPhone ←→ Dongle ←USB(0x51 role-switch)→ Android (gadget g2)
                                           ├── FunctionFS (iap2) ←→ cpbridge ←TCP:19876→ DiPlay (iAP2/MFi/CarPlay control)
                                           └── NCM (usb0, fe80::2) ←→ iPhone AirPlay client → DiPlay AirPlay server (port 7000)
```

## Files on Android device (`/data/local/tmp/`)

| File | Purpose |
|------|---------|
| `cpbridge` | Socket bridge binary (configures `usb0`, captures `cp.pcap`) |
| `setup.sh` | Turns the spare configfs gadget g2 into iAP2 FunctionFS + CDC-NCM |
| `cpswitch` | Old standalone role-switch tool |
| `cpswitch2` | Old standalone tool with iAP2 detect |

## Files in project

| File | Purpose |
|------|---------|
| `mobile/src/debug/java/com/shilapi/xcertplay/dongle/DongleBridgeTestActivity.kt` | Test activity: full iAP2 + MFi + CarPlay control flow |
| `mobile/src/debug/AndroidManifest.xml` | Registers DongleBridgeTestActivity |
| `shared/src/main/java/com/shilapi/xcertplay/transport/SocketDuplexByteStream.kt` | TCP socket BlockingDuplexByteStream |

## Key DiPlay source files

| File | Key APIs |
|------|----------|
| `shared/.../transport/Iap2WiredControlClient.kt` | `powerSourceUpdate(mA)`, `subscriptions()`, `carPlayAvailabilitySummary()` |
| `shared/.../transport/Iap2WiredCarPlayEndpoint.kt` | Data class: ipv6Addresses, airPlayPort, publicKey, sourceVersion, deviceIdentifier |
| `shared/.../iap2/message/Iap2CarPlayMessages.kt` | `startSession(wiredIpv6Addresses, airPlayPort, publicKey, sourceVersion, deviceIdentifier)` |
| `shared/.../iap2/session/Iap2Session.kt` | `openWireless()`, `send()`, `recv()`, `awaitReady()` |
| `shared/.../transport/Iap2LinkChannel.kt` | `openWireless()` = initiateNegotiation=false, WIRELESS_LINK_CONFIG |
| `shared/.../airplay/AirPlayIdentity.kt` | `generate()` → Ed25519 keypair, `publicKeyHex` |
| `shared/.../mfi/LocalMfiAuthenticationClient.kt` | `load(dir)`, `readCertificate()`, `signChallenge()` |
| `shared/.../orchestration/CarPlayRuntimeConfig.kt` | `linkLocal` defaults to `fe80::2` |

## Test commands

Push `cpbridge` and `setup.sh` once (see Build commands), unlock the phone, then from Git Bash:

```sh
dongle/run.sh <log-dir>
adb logcat -s DongleBridge:*
dongle/stop.sh   # afterwards, or DiPlay's own USB connect button crashes the app
```

## Build commands

```sh
# APK (needs JAVA_TOOL_OPTIONS for JDK 25 on Windows)
set JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=C:/tmp"
./gradlew :mobile:assembleDebug
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk

# cpbridge native binary
NDK="C:/Users/khanhtran/AppData/Local/Android/Sdk/ndk/29.0.14206865"
CC="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/clang --target=aarch64-linux-android29"
$CC -o cpbridge dongle/android/cpbridge.c -static -O2
adb push cpbridge /data/local/tmp/cpbridge
adb push dongle/android/setup.sh /data/local/tmp/setup.sh
adb shell 'su -c "chmod 755 /data/local/tmp/cpbridge"'
```

## Successful test log (2026-10-26 19:55)

```
iAP2 link ready
first message: id=0x1d00 payload=0B
dongle sent StartIdentification — sending IdentificationInformation
identification response: 0x1d02
identification accepted, running MFi auth
*** MFi AUTHENTICATION SUCCEEDED ***
=== PHASE: Power + Subscriptions ===
sent PowerSourceUpdate (500mA)
sent subscription 0x5000 (NowPlaying)
sent subscription 0x5200 (RouteGuidance)
sent subscription 0xae00 (Power)
sent subscription 0x4157 (Communications)
sent subscription 0x4154 (CallState)
all subscriptions sent
=== PHASE: Waiting for CarPlay messages ===
rx 0x4300 payload=54B — CarPlay availability received
  wiredAvailable=true usbTransport=18091ea76865b5e827a9e6d2ef62d69222a93e99
*** SENT CarPlayStartSession (0x4301) ***
  ipv6=[fe80::2], port=7000, deviceId=AA:BB:CC:DD:EE:FF
rx 0x5001 — NowPlayingUpdate (iPhone responding!)
rx 0x5001 — NowPlayingUpdate (app info: com.l.y)
rx 0x5201 — RouteGuidanceUpdate
rx 0xae01 — PowerUpdate (charging=1)
[16s later] ERROR: IOException: iAP2 packet 109 was not acknowledged
```

## Key technical notes

- **Use `openWireless()` not `open()`** — `open()` sends SYN (initiator), dongle responds with 2 SYN+ACK frames causing a sequence gap. `openWireless()` lets dongle initiate.
- **Don't use `Iap2IdentificationClient.identify()`** — it internally calls `recv()` waiting for StartIdentification which we already consumed. Send IdentificationInformation directly.
- **`Iap2ParameterList.parameters` is private** — use `asList()`, `first(id)`, `require(id)`.
- **cpbridge accepts TCP BEFORE role switch** — critical timing: dongle sends iAP2 detect within ~0.6s of gadget enable, so the bridge must already be connected.
- **Gradle on Windows with JDK 25** — needs `JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=C:/tmp"` to fix UnixDomainSockets.connect0 error.
- **Activity component name** — `com.shihab.diplay.hudtest/com.shilapi.xcertplay.dongle.DongleBridgeTestActivity` (app package differs from class package).
