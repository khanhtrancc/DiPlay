# Giao thức giao tiếp với dongle CarPlay (AIBox-BT-013E)

Tài liệu này ghi những gì đã **quan sát được** khi Android đóng vai "xe" và nói chuyện với dongle, đủ để thêm tính năng vào app mà không phải dò lại.
Quy trình test, máy test và script nằm ở [TESTING.md](TESTING.md).

Nhãn dùng trong tài liệu:

- **[OK]** đã thấy chạy thật trong log ngày 2026-12-15 hoặc 2026-12-14.
- **[CODE]** có sẵn trong code DiPlay, **chưa thử qua dongle**.

## 0. Toàn cảnh

```
iPhone ──(không dây)── Dongle ──USB── Android (rooted)
                        │              ├─ gadget iface 0: FunctionFS "iAP2"  ⇄ cpbridge ⇄ TCP 127.0.0.1:19876 ⇄ app
                        │              └─ gadget iface 1+: CDC-NCM usb0 fe80::2 ⇄ AirPlay server của app, port 7000
```

- Dongle đóng vai **iPhone** (iAP2) và **AirPlay sender**. App đóng vai **đầu xe (accessory)** và **AirPlay receiver**.
- Kênh USB iAP2 dùng để xác thực MFi, khởi tạo CarPlay và nhận metadata (bài hát, cuộc gọi, dẫn đường).
- Kênh NCM (IPv6 link-local) dùng cho hình, tiếng, cảm ứng, nút bấm.
- Thư viện MFi offline, iAP2, AirPlay đều dùng lại nguyên của DiPlay. Phần mới chỉ là tầng USB (`cpbridge`) và cách bind AirPlay vào `usb0`.

## 1. USB

### 1.1 Dongle khi là thiết bị (lúc mới cắm)

| Trạng thái | USB |
|---|---|
| Chưa có iPhone | MTP `smartlinkBox`, `2717:FF40`, bus name `AIBox-BT` |
| iPhone đã nối không dây | giả lập iPhone: `05AC:12A8`, `bcdDevice 0x0901`, manufacturer `Apple Inc.`, product `iPhone`, serial = USB identifier của iPhone thật |

Bốn configuration của bản giả lập (descriptor đầy đủ: `results/*-info.log`):

| Config | Interface |
|---|---|
| 1 | PTP (class 06/01/01; EP 0x01, 0x81, 0x83) |
| 2 | Audio control + Audio streaming (ISO IN 0x81, mps 192) + HID (INT IN 0x83) |
| 3 | PTP + usbmux (ff/fe/02; bulk 0x02/0x82) |
| 4 | PTP + usbmux + ff/fd/01 (alt 1, 2; bulk 0x05/0x86, mps 512) |

Vendor request (đo từ PC bằng `usb_tests.py`):

| bRequest | bmRequestType | Kết quả |
|---|---|---|
| `0x51` wValue=1, wIndex=0 | 0x40 (OUT) | **Nhận. Dongle đổi sang USB host.** [OK] |
| `0x53` | 0xC0 (IN) | trả `01 00 00 00` [OK] |
| `0x45` (đổi chế độ, như iPhone) | IN | STALL [OK] |
| `0x52` (bật CarPlay host mode) | | STALL [OK] |
| mọi vendor IN khác 0x00–0xFF | | STALL [OK] |

Kết luận: **đường host mode** của app (`IphoneUsbHost.kt`, 0x45 → 0x52 → usbmux) **không dùng được** với dongle này.
Chỉ có đường **role switch**: Android phải làm USB device.

### 1.2 Trình tự role switch [OK]

`cpbridge` làm đúng thứ tự này. Thời gian tính từ lúc `cpbridge` khởi động, lấy từ phiên 12:35:

| t (s) | Bước |
|---|---|
| 0 | Ghi FunctionFS descriptor + string vào `ep0` |
| | `listen(127.0.0.1:19876)` và **chờ app kết nối trước** |
| 1.404 | Gửi control transfer `0x40 / 0x51 / wValue=1 / wIndex=0 / len=0` qua `/dev/bus/usb/*` tới thiết bị VID 05AC |
| 1.404 | Tháo gadget g1 (`echo > g1/UDC`), ghi `device` vào `/sys/class/usb_role/a600000.ssusb-role-switch/role` |
| +0.3 | Ghi `a600000.dwc3` vào `g2/UDC` |
| 1.705 | ep0 event `BIND` |
| 2.023 | ep0 event `ENABLE` → cấu hình `usb0` (mục 3.1) |
| 2.036 | Trao đổi iAP2 detect |

- Sau 0x51 dongle chỉ chờ **khoảng 4 giây**. Không thấy gadget thì nó quay về làm iPhone giả (đo trên PC: cắm lại sau 4–4.5 s).
- Vì vậy app phải kết nối vào bridge **trước** khi gửi 0x51.
- Hết phiên: tháo `g2/UDC`, ghi `host` vào role.

### 1.3 Gadget mà Android phải trình ra [OK]

`idVendor 0x1d6b`, `idProduct 0x0104`, `bcdUSB 0x0200`, config `bmAttributes 0xc0`, `MaxPower 500`. Hai function:

1. `ffs.iap2`: interface class `ff`, subclass `f0`, protocol `00`, string **`iAP Interface`**, 2 bulk endpoint
   (IN `0x81` → file `ep1`; OUT `0x02` → file `ep2`; mps 64 FS / 512 HS).
2. `ncm.cp`: CDC-NCM chuẩn của kernel.

Setup request trên ep0 (nếu có): IN trả toàn byte 0, OUT đọc bỏ.

## 2. iAP2 (qua FunctionFS bulk, dạng byte stream)

### 2.1 Tầng link [OK]

Bytes thật, 29 ms đầu:

```
app    → ff 55 02 00 ee 10                        detect (marker)
dongle → ff 55 02 00 ee 10                        echo
app    → ff5a001d80630000a70104ffff0fa001f404030a00020b02010c010229      SYN
dongle → ff5a001dc024630043017fffff0fa001f404030a00020b02010c0102ae      SYN+ACK
app    → ff5a000940632400d7                       ACK
```

Sau đó dữ liệu chạy ở session `0x0a` (control), khung `ff 5a <len:2> <ctl> <seq> <ack> <session> <cksum>`, payload là CSM `40 40 <len:2> <msgId:2> <params…>`.

**Bắt buộc dùng `Iap2Session.openWireless()`** (tên gây nhầm, đây vẫn là USB): nó gửi marker rồi **chờ echo** mới gửi SYN.
`open()` gửi SYN ngay, dongle trả hai SYN+ACK và lệch sequence.

### 2.2 Trình tự message [OK]

| # | Hướng | ID | Tên | Ghi chú |
|---|---|---|---|---|
| 1 | dongle → app | `0x1D00` | StartIdentification | rỗng |
| 2 | app → dongle | `0x1D01` | IdentificationInformation | 290 B, mục 2.3 |
| 3 | dongle → app | `0x1D02` | IdentificationAccepted | |
| 4 | dongle → app | `0xAA00` | RequestAuthenticationCertificate | |
| 5 | app → dongle | `0xAA01` | AuthenticationCertificate | PKCS#7 MFi, ~617 B |
| 6 | dongle → app | `0xAA02` | RequestAuthenticationChallengeResponse | challenge 32 B |
| 7 | app → dongle | `0xAA03` | AuthenticationResponse | chữ ký 64 B |
| 8 | dongle → app | `0xAA05` | AuthenticationSucceeded | |
| 9 | app → dongle | `0xAE03` | PowerSourceUpdate | 500 mA |
| 10 | app → dongle | `0x5000 0x5200 0xAE00 0x4157 0x4154` | đăng ký NowPlaying, RouteGuidance, Power, Communications, CallState | `Iap2WiredControlClient.subscriptions()` |
| 11 | dongle → app | `0x4300` | CarPlayAvailability | `wired { available=1, usbIdentifier=<serial USB> }` |
| 12 | app → dongle | `0x4301` | CarPlayStartSession | mục 2.4 |
| 13 | dongle → app | `0x5001 0x5201 0xAE01 0x4158 0x4155` | metadata từ iPhone | liên tục, mục 2.5 |

Từ detect đến xong MFi khoảng 1,2 s.

Dongle đôi khi có thể gửi `0xAA00` trước mà không có Identification. Test activity có nhánh xử lý (`authenticateWithoutIdentification`), phiên này không gặp.

### 2.3 IdentificationInformation đã được chấp nhận [OK]

| Param | Giá trị |
|---|---|
| 0–5 | name `DiPlay`, model `DiPlay1,1`, manufacturer `DiPlay`, serial `DIPLAY0001`, fw `1.0`, hw `1.0` |
| 6 MessagesSentByAccessory | `AA01 AA03 5000 5002 5200 5203 AE00 AE02 4157 4159 4154 4156 AE03 4301` |
| 7 MessagesReceivedFromDevice | `AA00 AA02 AA04 AA05 EA00 EA01 5001 5201 5202 AE01 4158 4155 4300` |
| 8, 9 | powerProvidingCapability 2, maxCurrentFromDevice 20 |
| 10 ExternalAccessoryProtocol | id 1, `com.shilapi.xcertplay` |
| 12, 13 | `en` |
| 16 USBHostTransport | componentID 0, name `USBHostTransport`, supported, interfaceNumber 0, available |
| 30 RouteGuidanceDisplayComponent | id 42, `RouteGuidance`, road name 64, storage 8 |

Tạo bằng `Iap2IdentificationClient.identificationInformation(Iap2IdentificationConfig(..., carPlayUsbInterfaceNumber = 0))`.
Muốn nhận thêm message (ví dụ vị trí `0xFFFA/0xFFFB`, vehicle status) thì phải khai ở đây.
**Đừng gọi `identify()`**: nó tự `recv()` chờ `0x1D00`.

### 2.4 CarPlayStartSession (0x4301) [OK]

| Param | Giá trị |
|---|---|
| 0 wired → 0 | `fe80::2` |
| 2 airPlayPort | u32 `7000` (port thật đã bind) |
| 3 deviceIdentifier | MAC giả suy ra từ public key, trùng `deviceID` trong `/info` |
| 4 publicKey | Ed25519, hex 64 ký tự (`AirPlayIdentity.publicKeyHex`) |
| 5 sourceVersion | `950.7.1` |

Server AirPlay phải **đang lắng nghe trước** khi gửi message này.

### 2.5 Metadata nhận được [OK]

| ID | Thấy gì | Giải mã sẵn trong code |
|---|---|---|
| `0x5001` NowPlaying | tên bài, app, trạng thái phát, vị trí; ~2 lần/giây | `media/CarPlayPlaybackStatus.kt` |
| `0x4158` Communications | tên nhà mạng, sóng | |
| `0x4155` CallState | mới thấy bản rỗng (không có cuộc gọi) | `hud/BydCarPlayCall.kt` |
| `0x5201` RouteGuidance | mới thấy bản rỗng (không dẫn đường) | `hud/BydHudRouteState.kt` |
| `0xAE01` Power | charging=1 | |

Đây là dữ liệu thật của iPhone đi qua dongle, nên dùng được cho HUD, cụm đồng hồ, widget.

## 3. Mạng NCM

### 3.1 Cấu hình `usb0` bắt buộc trên Android [OK]

`cpbridge` làm khi gadget `ENABLE`:

```sh
ip link set usb0 up
echo 1 > /proc/sys/net/ipv6/conf/usb0/keep_addr_on_down
ip -6 addr add fe80::2/64 dev usb0 nodad                      # và thêm lại nếu mất (poll 200 ms)
ip -6 rule add oif usb0 lookup <1000 + ifindex> pref 9000     # nếu thiếu, SYN không có SYN-ACK
```

Trong app, `NetworkInterface` không liệt kê `usb0`. Lấy index bằng `Os.if_nametoindex("usb0")`, rồi bind
`Inet6Address.getByAddress(null, <fe80::2>, index)`. App cần quyền `ACCESS_LOCAL_NETWORK` (Android 17).

### 3.2 Dongle làm gì trên mạng [OK]

- Địa chỉ link-local riêng, đổi theo phiên.
- Quảng bá mDNS `AIBox-BT-013E._carplay-ctrl._tcp.local` (SRV port 50721). DiPlay **không cần** trả lời hay kết nối tới.
- Có gửi DHCPv4 discover; không cần trả lời.
- Sau `0x4301`, dongle tự mở TCP tới `[fe80::2]:7000`.

### 3.3 Cổng của một phiên (12:35) [OK]

| Kênh | Cổng phía app | Ghi chú |
|---|---|---|
| Control RTSP (TCP) | 7000 | cố định |
| Event (TCP) | 40361 | app cấp trong SETUP đầu; dongle kết nối tới |
| Timing (UDP) | 35096 | dongle dùng 39994 |
| Video (TCP) | 43199, sau đó 45523 | cấp mỗi lần SETUP stream 110 |
| Audio data / control (UDP) | 49861 / 60514 | stream 100 |

Trừ 7000, mọi cổng là ngẫu nhiên.

## 4. AirPlay / CarPlay control

Toàn bộ đã cài trong `shared/.../airplay/`. Khởi động bằng:

```kotlin
CarPlayVpnService.attachWireless(bindAddress, config, identity, PairingStore(), mfi, listener, media)
```

Không cần bật VPN.

### 4.1 Trình tự request (dongle → app) [OK]

| t | Request | Nội dung |
|---|---|---|
| 0.00 | `POST /pair-setup` ×3 | TLV8, `X-Apple-HKP: 0`, User-Agent `AirPlay/566.25.21`, client name `AIBox-BT-013E` |
| +0.54 | `POST /pair-verify` ×2 | `X-Apple-HKP: 2` |
| +0.59 | `POST /auth-setup` | MFi-SAP, trả 711 B |
| +0.61 | `SETUP /` | thông tin phiên, mục 4.2 |
| +0.63 | `GET /info` | app trả 4622 B, mục 4.3 |
| +0.73 | `RECORD /` | phiên active |
| +0.84 | `POST /command` | `modesChanged`, `disableBluetooth{deviceID}` |
| +0.97 | `SETUP` streams `[110]` | **màn hình chờ của dongle** |
| +3.2 | `TEARDOWN` streams `[110]` | chỉ đóng stream, phiên vẫn sống |
| +3.66 | `SETUP` streams `[100]` | audio media |
| +3.80 | `SETUP` streams `[110]` | **CarPlay của iPhone** |
| mỗi 2 s | `POST /feedback` | app trả đồng hồ audio của stream 100 |

Mọi request dùng header `CSeq`, body là binary plist.

**Bẫy quan trọng:** dongle đóng socket video của màn hình chờ **trước** khi gửi TEARDOWN.
Nếu coi đóng socket là hết phiên thì mất kết nối sau vài giây.
Đã sửa trong `CarPlayMediaEngine` (chờ 1 s).

### 4.2 SETUP đầu tiên

```
request : {name:'AIBox-BT-013E', model:'iPhone8.1', osBuildVersion:'19A404', sourceVersion:'566.25.21',
           deviceID:<MAC>, macAddress:<MAC>, sessionUUID:<UUID>, timingPort:39994,
           features:['uiContext','viewAreas','cornerMasks','focusTransfer','altScreen']}
response: {timingPort:35096, eventPort:40361, enabledFeatures:['iAPChannel','viewAreas']}
```

Dongle khai `altScreen`, nên màn hình phụ (stream 111) **có thể** chạy. [CODE]

### 4.3 `/info` đã dùng [OK]

Sinh bởi `AirPlayInfoPlist.build(config)`. Giá trị chính:

| Khóa | Giá trị |
|---|---|
| `sourceVersion` | `950.7.1` |
| `name` / `manufacturer` / `model` | `DiPlay` |
| `features` | 418060152546 |
| `statusFlags` | 4 |
| `displays` | 1 màn: type 110, 1280×720, 200×112 mm, 30 fps, `features=10`, `primaryInputDevice=1` |
| `hidDevices` | touch `2a2a2a2a`, knob `2a2a2a2b`, media `2a2a2a2c`, telephony `2a2a2a2d` |
| `audioFormats` | 9 mục, entertainment **44100**, `microphone=true` |
| `extendedFeatures` | `vocoderInfo`, `enhancedRequestCarUI` |

**Phải khai 44100 + microphone.** Khai 48000 và không micro thì dongle không mở stream audio nào (hai thứ được đổi cùng lúc, chưa tách xem cái nào quyết định).

### 4.4 Video (stream 110) [OK]

- `SETUP {type:110, uuid:<MAIN_UUID>, latencyMs:25, streamConnectionID}` → `{type:110, dataPort}`.
- H.264 mã hóa, giải mã bằng `ScreenStream` + `AndroidMediaSink`.
- 1280×720; 6–22 fps tùy nội dung; tới ~5 Mbps.
- Chạm → khung hình mới: trung bình 50–180 ms.

### 4.5 Audio ra (stream 100) [OK]

```
request : {type:100, audioType:'media', audioFormat:2048 (0x800), audioLatencyMs:32, streamConnectionID}
response: {type:100, dataPort, controlPort, streamConnectionID}
```

- PCM 16 bit stereo 44,1 kHz, RTP qua UDP, mã hóa; gói 1452 B (1416 B payload = 354 frame).
- Android tạo `AudioTrack` usage `MEDIA`, 44100 Hz. `dumpsys audio` thấy `state:started` trên loa ngoài. Người dùng chưa xác nhận rõ là nghe được.
- Type 101 (alert/guidance) và 102 (AAC) chưa thấy dongle mở. [CODE]

### 4.6 Lệnh từ app → iPhone (`POST /command` trên kênh event)

Tất cả là method của `AirPlaySession`:

| Tính năng | Gọi | Lệnh trên dây | Trạng thái |
|---|---|---|---|
| Chạm (2 ngón) | `sendTouch(List<AirPlayContact>)`, x/y 0..1 | `hidSendReport` uuid `2a2a2a2a` | **[OK]** |
| Siri | `invokeSiri()` | `requestSiri {siriAction:2}` rồi `{3}` | [CODE], cần micro |
| Play/Pause/Next/Prev | `sendMedia(CarPlayMediaButton.*)` 1=play 2=pause 3=toggle 4=next 5=prev | HID `2a2a2a2c` | [CODE] |
| Nghe / gác máy | `sendTelephony(1)` / `sendTelephony(3)` | HID `2a2a2a2d` | [CODE] |
| Núm xoay, Home, Back | `sendKnob(AirPlayKnobState(...))`, `sendKnobSelect(down)` | HID `2a2a2a2b` | [CODE] |
| Ngày/đêm | `setNightMode(bool)` | `setNightMode {nightMode}` | [CODE] |
| Đổi vùng hiển thị | `showViewArea(i)` | `updateViewArea` | [CODE] |
| Zoom bản đồ cụm đồng hồ | `changeMapZoomLevel(in)` | cần stream 111 | [CODE] |
| Gói iAP2 qua AirPlay | `sendIapMessage(bytes)` | `iAPSendMessage {data}` | [CODE] |

Định dạng report:

- Touch: 12 byte = 2 × `[slot, down, x:u16le, y:u16le]`, tọa độ pixel 1280×720.
  Ví dụ thật: `00 01 3a00 1c01 01 00 0000 0000` = ngón 0 đang chạm tại (58, 284).
- Media / Telephony: 1 byte chỉ số, rồi gửi `0` để nhả.
- Knob: 4 byte `[bit0 select, bit1 home, bit2 back][x][y][wheel]`.

### 4.7 `modesChanged` (dongle → app)

```
{type:'modesChanged', params:{appStates:[{appStateID:1,speechMode:-1,entity:0},{appStateID:2,entity:0},{appStateID:3,entity:0}],
                              resources:[{resourceID:1,entity:E,permanentEntity:E},{resourceID:2,entity:E,permanentEntity:E}]}}
```

`resourceID` 1 = màn hình, 2 = audio. `entity` 1 = iPhone đang giữ, 2 = xe đang giữ.
Theo quy ước CarPlay (code DiPlay không giải mã): appState 1 = speech (Siri), 2 = phone call, 3 = turn-by-turn. Dùng để biết khi nào nhường audio hoặc hiện UI của xe.

## 5. Muốn thêm tính năng thì sửa ở đâu

Điểm bắt đầu: `mobile/src/debug/java/com/shilapi/xcertplay/dongle/DongleBridgeTestActivity.kt`.

| Tính năng | Việc cần làm |
|---|---|
| Micro, Siri, gọi điện | `CarPlayMediaEngine(mediaSink, microphoneEnabled = true)` (mặc định `false`, nên hiện **không thu tiếng**). Quyền `RECORD_AUDIO` đã cấp. Thu âm ở `media/MicrophoneUplink.kt`. |
| Nút vô lăng | `onKeyDown` → `sendMedia` / `sendTelephony` / `invokeSiri` |
| Ngày/đêm | gọi `setNightMode` khi cấu hình UI đổi |
| Hiện tên bài, HUD | trong vòng `recv()` của iAP2, giải mã `0x5001`, `0x4155`, `0x5201` |
| Vị trí xe → iPhone | khai thêm message vị trí khi Identification; xem `Iap2LocationClient.kt` |
| Kết nối lại | hiện **chưa có**: hết phiên phải chạy lại `run.sh`. Cần vòng lặp: đóng session, `g2/UDC` rỗng, role `host`, chờ dongle hiện lại `05AC:12A8`, gửi 0x51 |
| Đưa vào app chính | app phải tự chạy `cpbridge` bằng root (`su`), thay cho `run.sh`; nối vào `CarPlayController` như một kiểu transport mới |

Giới hạn cứng:

- Cần **root + configfs + FunctionFS + USB role switch**. Đầu Camry TS8 (không root, kernel 3.10) **không chạy được** đường này.
- Đường dẫn UDC, role switch, tên gadget (`g2`) và `usb0` đang viết cứng cho máy Xiaomi test.

## 6. Chưa biết

- Dongle có kiểm tra chứng chỉ MFi thật hay chấp nhận mọi chữ ký.
- Dongle chuyển tiếp nguyên bản hay tự dựng lại các lệnh HID ngoài touch.
- `0x51` với wValue khác 1; `0x53` với tham số khác.
- Stream 101, 102, 111, data stream 130.
- Lỗi `iAP2 packet ... was not acknowledged` sau 16 s từng gặp ở một phiên trước (2026-10-26); phiên 2026-12-15 không gặp.
