# Phone relay: app trên điện thoại hiện trên màn xe

Trạng thái: **đang làm**. CarPlay từ DiPlay đã chạy trên phone 2 (giả HU) qua hub: hình, tiếng, touch (bước 1–6). Còn phím vô lăng đầy đủ và chạy trên TS8; xem mục 4.

Trạng thái chi tiết, việc tiếp theo và nguyên tắc cho các phiên sau: `docs/PHONE_RELAY_STATUS.md` (giống `docs/STATUS.md` trong Phone-Relay).

## 1. Mục tiêu

```
                        Phone (root)                                              HU (Android 6, không root)
iPhone ─BT+Wi-Fi─► DiPlay (nguồn) ──┐
                                    ├─ socket nội bộ ─► Relay Hub ══USB AOA══► Relay Display
(sau này) open-headunit (nguồn) ────┘                  (relay-hub)            (relay-display)
                                                                              hình, tiếng, touch, phím vô lăng
```

Ba phần, ba nơi:

| Phần | Chạy trên | Repo | Package |
|---|---|---|---|
| Relay Hub | phone | `D:\Projects\me\CarApps\Phone-Relay` (module `relay-hub`) | `com.shilapi.relayhub` |
| Relay Display | HU | `D:\Projects\me\CarApps\Phone-Relay` (module `relay-display`) | `com.shilapi.relaydisplay` |
| Nguồn CarPlay | phone | DiPlay (repo này), chỉ thêm phần nguồn | `com.shihab.diplay` |

Thư viện giao thức `relay` (minSdk 19) nằm trong Phone-Relay; DiPlay và open-headunit chép bản của nó cho phần nguồn. Ba bản phải giống nhau.

- **Relay Hub** chỉ lo nói chuyện với HU: giữ cáp USB, báo HU có những app nguồn nào, và khi HU chọn thì mở app nguồn đó.
- **App nguồn** (bản này: DiPlay) được hub mở lên, rồi **tự kết nối đến HU** qua hub. Hub chỉ chuyển byte, không hiểu nội dung phiên.
- **Relay Display** là app riêng, nhẹ, chạy trên Android 6.0 (API 23), không root. Một **foreground service** giữ kết nối USB từ lúc khởi động; activity chỉ để hiển thị. Không dùng DiPlay trên HU.
- **Nguồn làm phần nặng:** DiPlay giải mã audio của CarPlay (AAC-ELD, AAC, ALAC…) ra **PCM** rồi gửi; hình gửi nguyên H.264/HEVC. HU chỉ cần `MediaCodec` cho hình và `AudioTrack` cho PCM, nên open-headunit sau này dùng được cùng HU.
- iPhone vẽ đúng kích thước màn HU (HU báo khi bắt tay), nên hình đầy màn, 1:1.
- **DiPlay sửa ít nhất có thể:** chỉ thêm file mới cho vai nguồn, chạm vào code cũ ở vài chỗ nối, để vẫn lấy được bản mới từ `origin` dễ dàng (mục 3.7).

### Ngoài phạm vi bản này

- **open-headunit (Android Auto)** làm nguồn thứ hai. Hub và giao thức đã sẵn cho nhiều nguồn (mục 9), nhưng chưa làm.
- Chuyển nguồn tự động (cuộc gọi, chỉ đường), trộn tiếng giữa các nguồn. **Mỗi lúc chỉ một nguồn chạy**; người lái tự chọn.
- Micro của HU. Siri và cuộc gọi dùng micro của phone.
- Mạng giữa phone và HU: **không dùng**. Phone và HU chỉ nói chuyện qua USB (mục 3.2).
- Cluster, HUD, dữ liệu xe của DiPlay trên HU.

## 2. Thiết bị test

| Vai | Máy | adb |
|---|---|---|
| Phone 1 (nguồn) | CPH1912, Android 8.1 (API 27), Magisk, 720 × 1520 @ 320 dpi, MediaTek (USB MUSB). DiPlay WIRELESS chạy ổn, iPhone vào chung Wi-Fi nhà. | `192.168.1.92:5555` (Wi-Fi) |
| Phone 2 (giả HU) | Xiaomi `2510DPC44G`, Android 17 (API 37), KernelSU, 1156 × 2510 @ 480 dpi | `adb-3dbf6780-Qh1uvQ._adb-tls-connect._tcp` (Wi-Fi) |
| HU thật (sau cùng) | Đầu Camry TS8, Android 6.0 (API 23), không root, 1280 × 720 | |
| iPhone | iPhone đã dùng để test wireless | |

| APK | Cài lên |
|---|---|
| Relay Hub (`Phone-Relay/relay-hub`) | phone 1 |
| DiPlay (`:mobile`, có phần nguồn) | phone 1 |
| Relay Display (`Phone-Relay/relay-display`) | phone 2, sau cùng là TS8 |

### 2.1 Test khi chưa có HU: phone 2 đóng vai HU

```
iPhone ─BT+Wi-Fi─► Phone 1 (Relay Hub + DiPlay nguồn) ══cáp USB══► Phone 2 (Relay Display, OTG = host)
                     adb qua Wi-Fi                                    adb qua Wi-Fi
```

- **Cáp:** phone 2 bật OTG để làm USB host; phone 1 làm USB device. Kiểm bằng `dumpsys usb` trên phone 2: thấy phone 1 (`22d9:2765`), sau bước AOA thấy `18d1:2d01`. Phone 2 cấp điện cho phone 1.
- **adb:** cổng USB của cả hai máy bận với cáp, nên chỉ dùng adb qua Wi-Fi.
- **Giả màn TS8 trên phone 2** (không cần root, trả lại bằng `wm size reset` và `wm density reset`):
  ```sh
  adb -s <phone2> shell wm size 720x1280
  adb -s <phone2> shell wm density 160
  ```
  Xiaomi (phone 2) từ chối `wm size` (thiếu `WRITE_SECURE_SETTINGS`). Bản debug của Relay Display có cách khác: ghi đè kích thước màn (px) báo cho nguồn, mm vẫn là của màn thật. Hình được co vào màn thật nên nên giữ đúng tỉ lệ màn (phone 2 đang dùng `1280x590`):
  ```sh
  adb -s <phone2> shell am start -n com.shilapi.relaydisplay/.DisplayActivity --ei test_width 1280 --ei test_height 590
  ```
  `--ei test_width 0 --ei test_height 0` để bỏ ghi đè. Áp dụng ở lần mở nguồn sau.
- **Quyền USB trên phone 2:** Android lưu "luôn cho phép" theo cặp vendor:product. Phone 1 có nhiều danh tính (`22d9:2765` adb, `22d9:2769` mtp+adb, `18d1:2d01` AOA), mỗi cái hỏi một lần; cài lại Relay Display có thể xoá lựa chọn cũ. Relay Display chỉ xin quyền khi thiết bị đã ở yên 2 s, để không hỏi cho danh tính tạm lúc phone đổi chế độ USB.
- **Phone 1 kẹt accessory** (sau khi cài lại app HU hoặc hub khi cáp vẫn cắm): cho phone 1 rời bus rồi về lại `mtp,adb` (về `adb` thì đổi danh tính và phải xin quyền lại):
  ```sh
  adb -s 192.168.1.92:5555 shell "su -c 'setprop sys.usb.config none; sleep 1; setprop sys.usb.config mtp,adb'"
  ```
- **Hub mở nguồn dùng gần nhất:** khi có cả Relay demo và DiPlay trên phone 1, HU chưa có thanh chọn nguồn nên hub mở nguồn dùng lần trước.
- **Nguồn dừng hoặc lỗi** (ví dụ cài lại DiPlay): màn trạng thái của HU ghi lý do; chạm vào màn để mở lại nguồn.
- **Phone 2 không thay được TS8 hoàn toàn:** Android 17 khác Android 6 ở hộp xin quyền USB, giới hạn chạy nền (app nền bị đóng băng), decoder. Code HU phải giữ API 23 (lint kiểm), và bước cuối vẫn chạy trên TS8.
- **Log:** `adb -s <phone2> logcat -s RelayDisplay` (có cả dòng log của hub, đánh dấu `[hub]`, ở bản debug) và `adb -s <phone1> logcat -s RelayHub`.

## 3. Thiết kế

### 3.1 Vì sao app nguồn đi qua hub mà không mở USB trực tiếp

- Một cáp AOA chỉ mở được bởi **một** app tại một thời điểm (`UsbManager.openAccessory` trả một file descriptor duy nhất).
- Nếu chuyển cáp qua lại giữa các app, HU mất kênh điều khiển trong lúc chuyển, và mỗi app phải xin quyền USB riêng.
- Vì vậy hub luôn giữ cáp. App nguồn mở một **kết nối logic** tới HU: nó nói thẳng giao thức phiên với HU, hub chỉ gắn số kênh và chuyển tiếp.
- Socket giữa app nguồn và hub là Unix domain socket trong phone (`LocalSocket`), không phải mạng.
- Wi-Fi và Bluetooth của phone chỉ dùng cho chặng iPhone → phone (CarPlay không dây).

### 3.2 Kênh USB: Android Open Accessory (AOA) — **đã chạy giữa phone 1 và phone 2**

- HU là USB host. `AoaHost` gửi control request AOA 51/52/53 với chuỗi `DiPlay` / `RelayHub` để đưa phone vào accessory mode (`18D1:2D00`–`2D05`), rồi mở hai bulk endpoint.
- Trên phone **chỉ Relay Hub** khai báo filter `USB_ACCESSORY_ATTACHED` cho chuỗi đó, nên Android mở hub mà không hỏi chọn app.
- Relay Display khai báo filter `USB_DEVICE_ATTACHED` (thiết bị AOA của Google, và thiết bị có interface MTP/PTP hoặc vendor như điện thoại). Lần đầu chọn "luôn dùng" thì những lần sau không hỏi quyền nữa.
- Mỗi lần đọc bulk luôn đọc đủ 16 KiB (`UsbChunkInputStream`). Không lần ghi nào kết thúc đúng biên gói USB: bộ ghi thêm một khung đệm 8 byte khi cần, vì AOA không gửi gói độ dài 0.
- Không cần root ở cả hai phía. HU sạc phone qua cùng sợi cáp.

### 3.3 Giao thức

Thư viện `relay` (Android library, minSdk 23, không phụ thuộc gì khác).

**Hai tầng:**

1. **Tầng kênh (USB, giữa hub và HU):** `magic D5 52 | channel:1 | len:4 | payload`. Big-endian.
   - `channel = 0`: kênh điều khiển giữa hub và HU.
   - `channel 1..254`: một phiên nguồn. Hub chỉ đọc header; payload chuyển nguyên.
   - `channel 255`: khung đệm, bộ đọc bỏ qua.
2. **Tầng phiên (giữa app nguồn và HU):** `type:1 | flags:1 | payload`. App nguồn ghi khung phiên vào socket nội bộ, hub bọc thêm `channel` khi gửi sang HU và bóc ra khi chuyển ngược lại.

**Kênh điều khiển (hub ⇄ HU)** — đã có:

| Hướng | Khung | Nội dung |
|---|---|---|
| HU → hub | `HU_HELLO` | phiên bản giao thức, id HU |
| hub → HU | `HUB_HELLO` | phiên bản, danh sách nguồn: id (tên package), nhãn, icon PNG 96 px |
| HU → hub | `START_SOURCE(id)` | mở nguồn này; nguồn đang chạy (nếu có) bị dừng trước |
| HU → hub | `STOP_SOURCE` | dừng nguồn đang chạy |
| hub → HU | `SOURCE_STATE(id, channel, state, lỗi)` | `starting`, `connected`, `stopped`, `failed` (mã + chuỗi ngắn để HU hiện) |
| cả hai | `PING`/`PONG` | mỗi giây; im 5 s thì coi là đứt; đo trễ |
| hub → HU | `LOG` | dòng log của hub, chỉ bản debug |

**Phiên nguồn (app nguồn ⇄ HU)** — chưa làm:

| Hướng | Khung | Nội dung |
|---|---|---|
| nguồn → HU | `SESSION_HELLO` | phiên bản, loại nguồn (CarPlay), hành động phím nguồn hỗ trợ |
| HU → nguồn | `DISPLAY_CAPS` | kích thước màn (px), kích thước vật lý (mm), safe area, codec HU giải mã được (H.264/HEVC, profile, kích thước tối đa), ngày/đêm, ngôn ngữ |
| nguồn → HU | `STATUS` | chờ iPhone, đang nối, đang chạy, lỗi; cờ `inCall` |
| nguồn → HU | `VIDEO_CONFIG`, `VIDEO_FRAME` | codec, SPS/PPS (VPS), NAL Annex-B kèm thời điểm |
| nguồn → HU | `AUDIO_START(stream, loại, rate, channels)`, `AUDIO_PCM(stream, mẫu 16-bit)`, `AUDIO_STOP(stream)` | `loại`: nhạc, chỉ đường, cuộc gọi, Siri, báo hiệu. PCM đã giải mã trên phone |
| nguồn → HU | `AUDIO_DUCK` | hạ tiếng nhạc khi có lời chỉ đường |
| nguồn → HU | `CORNER_MASK` | PNG bo góc (nếu nguồn có) |
| HU → nguồn | `TOUCH` | danh sách điểm chạm theo toạ độ luồng hình |
| HU → nguồn | `KEY` | hành động ngữ nghĩa (mục 3.9), down/up |
| HU → nguồn | `KEYFRAME_REQUEST` | HU vừa gắn Surface hoặc decoder lỗi |
| HU → nguồn | `APPEARANCE` | ngày/đêm |
| cả hai | `SESSION_END` | kết thúc phiên có lý do |

- Hub ghi ra USB theo hàng đợi ưu tiên: kênh điều khiển > điều khiển phiên/input > audio > video. App nguồn tự bỏ khung video tới keyframe kế tiếp khi bị nghẽn, rồi xin keyframe.
- PCM 48 kHz stereo 16-bit là 1,5 Mbit/s, thừa chỗ trên USB 2.0.

### 3.4 Relay Hub (Phone-Relay, `relay-hub`)

- `HubService` (foreground service, loại `connectedDevice`), chạy khi accessory được cắm — **đã có phần 1 và 4**:
  1. Mở accessory, chờ `HU_HELLO`, gửi `HUB_HELLO` với danh sách nguồn.
  2. Nhận `START_SOURCE(id)` → dừng nguồn cũ (gửi `SESSION_END`, chờ nó đóng socket tối đa 3 s, rồi cắt) → mở nguồn mới (mục 3.5).
  3. Mở `LocalServerSocket` (abstract namespace). Khi app nguồn kết nối: kiểm tra danh tính (mục 3.6), gán `channel`, gửi `SOURCE_STATE connected` cho HU, rồi chuyển byte hai chiều.
  4. Rút cáp hoặc HU im 5 s → đóng link, giữ nguồn chạy 45 s chờ nối lại, sau đó mới gửi `SESSION_END` cho nguồn. Service vẫn chạy để tự nối lại.
- **Tìm nguồn:** app nguồn khai báo một service lọc theo action `com.shilapi.relay.SOURCE`. Hub dùng `PackageManager.queryIntentServices` — **đã có**.
- **Giao diện:** trang trạng thái với log, không có nút ngắt kết nối (muốn ngắt thì rút cáp). Mở hub từ launcher khi cáp vẫn cắm thì hub nối lại.
- Hub giữ `WakeLock` khi đang chạy.

### 3.5 Hub mở app nguồn thế nào

1. Hub `bindService` (`BIND_AUTO_CREATE | BIND_IMPORTANT`) vào service nguồn của package được chọn, gửi kèm tên socket của hub và một **token** dùng một lần. Bind khởi động process của app nguồn nếu nó chưa chạy, và không bị giới hạn chạy nền của Android 8+.
2. App nguồn gọi `startForeground`, rồi **tự kết nối** tới socket của hub, gửi token, rồi gửi `SESSION_HELLO` cho HU.
3. Hub giữ binding suốt phiên. Dừng nguồn = `SESSION_END` + `unbindService`.
4. App nguồn chạy **không cần giao diện trên phone**. Nếu bắt buộc phải mở activity: Android 8.1 cho service mở bằng `FLAG_ACTIVITY_NEW_TASK`; Android 10+ phải dùng `su -c am start …`.
5. App nguồn chết, hoặc socket đứt mà không có `SESSION_END` → hub mở lại sau 1, 3 và 8 s, rồi mới gửi `SOURCE_STATE failed` kèm lỗi cuối của nguồn cho HU. App nguồn khác phiên bản giao thức thì báo `failed` ngay. Hub không tự chuyển sang nguồn khác.

### 3.6 Danh tính giữa hub và app nguồn

- Hub kiểm tra `LocalSocket.getPeerCredentials().uid` thuộc đúng package nó vừa mở, và token khớp.
- App nguồn kiểm tra đầu bên kia là Relay Hub: uid thuộc package hub, chứng chỉ ký khớp SHA-256 được ghim trong app nguồn.
- Service nguồn exported nhưng chỉ làm một việc: kết nối tới hub đã được xác minh.

### 3.7 DiPlay vai nguồn (phone) — sửa ít nhất có thể

**File mới** (gói `com.shilapi.xcertplay.relay`, trong `:common` hoặc `:mobile`; không đổi file cũ trừ chỗ nối):

- Bản chép thư viện `relay`.
- `RelaySourceService` (exported, action `com.shilapi.relay.SOURCE`): nhận bind từ hub, `startForeground`, kết nối hub, gửi `SESSION_HELLO`, chờ `DISPLAY_CAPS`.
- `RelayMediaSink : MediaSink`:
  - Video: `onVideoConfig`/`onVideoFrame` → `VIDEO_CONFIG`/`VIDEO_FRAME`.
  - Audio: giải mã RTP ra PCM ngay trên phone (dùng bộ giải mã mà `AndroidMediaSink` đang dùng, gọi qua hàm có sẵn chứ không sửa nó), gửi `AUDIO_PCM`.
  - Micro: để đường micro cục bộ của DiPlay lo như hiện tại.
  - `KEYFRAME_REQUEST` gọi recovery handler của video.
- `RelayInputRouter`: `TOUCH`/`KEY` → `CarPlayController.sendTouch`, `sendMediaButton`, `sendKnob`, `requestSiri`, `answerCall`, `endCall`, `showViewArea` (các hàm public có sẵn).

**Chỗ nối vào code cũ** (dự kiến vài dòng, xác nhận khi làm):

- Manifest: khai báo `RelaySourceService`.
- Khởi động `CarPlayController` chế độ WIRELESS với `AirPlayDisplayConfig` từ `DISPLAY_CAPS` và `RelayMediaSink`. Nếu `CarPlayController` không nhận sink từ ngoài được thì thêm đúng một tham số/điểm nối, không sửa luồng khác.
- Khi nguồn relay chạy thì dừng phiên CarPlay cục bộ (nếu có), vì chỉ có một Wi-Fi/BT.

Không đổi Settings, chuỗi dịch hay giao diện của DiPlay.

### 3.8 Relay Display (Phone-Relay, `relay-display`) — **đã có phần service và link**

- `RelayDisplayService`: foreground service, chạy từ lúc boot (`BootReceiver`), giữ màn hình kết nối kể cả khi activity ở nền.
  - Nghe `USB_DEVICE_ATTACHED`/`DETACHED`, xin quyền USB, hỏi `GET_PROTOCOL`, chuyển phone sang AOA, mở link, chạy `DisplaySession` (hello, ping, log).
  - Thiết bị không nói AOA thì bỏ qua cho tới khi cắm lại. Link đứt thì 2 s sau quét lại.
  - Sẽ thêm: `START_SOURCE` cho nguồn chọn lần trước, nhận phiên nguồn, giải mã hình, phát PCM.
- `UsbAttachActivity`: activity trong suốt nhận intent cắm USB, chuyển thiết bị cho service.
- `DisplayActivity`: hiện log; sẽ thành màn hình hiển thị:
  - `SurfaceView` + `MediaCodec` cho hình; `AudioTrack` theo loại luồng (nhạc `STREAM_MUSIC`, chỉ đường, cuộc gọi `STREAM_VOICE_CALL`), duck theo `AUDIO_DUCK`.
  - Touch: `MotionEvent` → toạ độ luồng hình → `TOUCH`.
  - Lớp trạng thái: "Đang chờ điện thoại", "Đang mở DiPlay…", "Đang chờ iPhone", lỗi.
  - Chỗ cho thanh chọn nguồn (giai đoạn open-headunit).
- Chỉ dùng API của Android 6.0; API mới hơn phải kiểm `SDK_INT` (lint `NewApi` kiểm).

### 3.9 Phím vô lăng

- Relay Display tự bắt phím: `KeyEvent` khi activity ở trước, và `MediaSession` khi ở nền (phím media của xe gửi tới app đang giữ media session).
- Đổi thành **hành động ngữ nghĩa**, gửi `KEY` (down/up):
  `PLAY_PAUSE, PLAY, PAUSE, NEXT, PREVIOUS, VOICE, ANSWER, HANG_UP, KNOB_LEFT, KNOB_RIGHT, KNOB_SELECT, KNOB_BACK, KNOB_UP/DOWN/LEFT/RIGHT, HOME`.
- Nhấn giữ phím thoại = `VOICE` giữ; HU biết đang có cuộc gọi qua cờ `inCall` trong `STATUS` để phím nghe/gác đúng nghĩa.
- DiPlay nguồn ánh xạ hành động sang hàm public của `CarPlayController` (mục 3.7). open-headunit sau này ánh xạ sang keycode Android Auto.
- Phím âm lượng **ở lại HU**: tiếng phát trên HU.
- Phím riêng của từng hãng xe (TS8) sẽ thêm khi test trên TS8.

## 4. Các bước

| # | Việc | Nơi | Trạng thái |
|---|---|---|---|
| 0 | DiPlay WIRELESS trên CPH1912 | DiPlay | **Xong**: chạy ổn |
| 1 | Thư viện `relay`: tầng kênh, khung điều khiển, link AOA hai phía | Phone-Relay | **Xong**: 18 unit test qua |
| 2 | Hub: accessory, kênh điều khiển, tìm nguồn, bind nguồn, socket nội bộ, chuyển byte | Phone-Relay | **Xong**: CarPlay chạy qua hub. Còn: pin SHA-256 của hub trong nguồn (DiPlay đang để trống) |
| 3 | Relay Display: service, AOA host, hello, ping | Phone-Relay | **Xong** trên phone 1 ⇄ phone 2 |
| 4 | Tầng phiên trong `relay`: khung media/input, `SessionSender` (ưu tiên điều khiển > tiếng > hình, bỏ hình tới keyframe khi nghẽn), unit test | cả ba | **Xong** |
| 5 | DiPlay nguồn: `RelaySourceService`, `RelayMediaSink` (PCM), `RelayInputRouter`, `RelayCarPlay` | DiPlay | **Xong**: file mới trong `common/.../xcertplay/relay/`; chỉ sửa `settings.gradle.kts`, `common/build.gradle.kts`, manifest của `common`. Vị trí gửi iPhone tắt trong chế độ relay |
| 6 | Relay Display: hình (decoder độ trễ thấp), tiếng (AudioTrack theo loại, duck), touch, màn trạng thái | Phone-Relay | **Xong** trên phone 2 |
| 7 | Phím vô lăng | Phone-Relay, DiPlay | **Một phần**: phím media/cuộc gọi của Android trên HU → `KEY` → nút media, knob, Siri, nghe/cúp máy của DiPlay. Chưa có nhấn giữ, chưa test Siri, cuộc gọi, mic |
| 8 | Chạy lại toàn bộ trên TS8. Đo trễ chạm→hình, bitrate, rút/cắm lại, phone tắt màn, dừng/mở lại nguồn | | Chưa |

Kiểm mỗi bước:
- Phone-Relay: lệnh trong `AGENTS.md` của nó.
- DiPlay: lệnh CI trong `AGENTS.md`.

## 5. Tiêu chí xong

- Cắm phone vào TS8: không chạm vào phone, hub mở DiPlay, CarPlay lên màn xe trong ≤ 15 s sau khi iPhone vào xe.
- Hình 1280 × 720 đầy màn, không méo.
- Nhạc, chỉ đường (có duck), cuộc gọi, Siri chạy; tiếng ra loa xe qua HU.
- Phím vô lăng: play/pause, next/prev, Siri (nhấn, giữ), nghe/từ chối cuộc gọi.
- Trễ thêm so với CarPlay chạy thẳng trên HU ≤ 50 ms (đo touch→hình).
- Rút cáp: hub dừng DiPlay sạch; cắm lại thì lên lại.
- DiPlay bị giết giữa chừng: HU hiện lỗi, chọn lại thì chạy lại.
- Chế độ cũ của DiPlay không đổi khi không dùng relay; diff của DiPlay so với `origin/main` nhỏ.

## 6. Rủi ro

| Rủi ro | Cách xử lý |
|---|---|
| TS8 không cho AOA (thiếu quyền USB host, kernel) | Test trên TS8 sớm nhất có thể với bản hiện tại (chỉ link). Không được thì thử gadget FunctionFS trên phone (đã có root) với HU đọc bulk qua `UsbDeviceConnection`. Vẫn chỉ USB. |
| Bulk USB 2.0 trên TS8 chậm hoặc giật | Hàng đợi ưu tiên, bỏ khung video; giảm bitrate bằng cài đặt FPS/độ phân giải có sẵn. |
| Decoder của TS8 (SP9832A) không giải được HEVC hoặc profile cao | `DISPLAY_CAPS` báo codec; nguồn chỉ bật HEVC khi HU nhận. |
| Giải mã audio trên phone 1 (Android 8.1) thêm trễ hoặc tốn CPU | Đo ở bước 8. |
| Hệ thống giết hoặc đóng băng process khi tắt màn / ở nền | Foreground service ở cả hub, nguồn và HU; hub giữ binding `BIND_IMPORTANT`, `WakeLock`. |
| Thư viện `relay` ba bản lệch nhau | Đổi cả ba cùng lúc; khi ổn định có thể tách thành repo riêng. |
| Dòng sạc từ HU không đủ | Đo ở bước 8. |

## 7. Quyết định

- **Thin client** thay vì phone giả iPhone có dây: giả iPhone cần hai phiên iAP2 và NAT IPv6 cho AirPlay đã mã hoá đầu-cuối, dễ vỡ.
- **HU là app riêng nhẹ**, không dùng DiPlay: DiPlay nặng và cần Android 7+; app HU chạy Android 6.
- **Audio giải mã trên phone, gửi PCM**: HU không cần biết codec của từng nguồn.
- **Hub là app riêng**, repo riêng: các app nguồn ngang hàng nhau, hub nhỏ và không phụ thuộc code CarPlay.
- **DiPlay chỉ thêm phần nguồn**: dễ lấy bản mới từ `origin`.
- **Hub giữ cáp, nguồn kết nối logic tới HU qua hub**: một cáp AOA chỉ một app mở được.
- **Hub chỉ chuyển byte** của phiên: thêm nguồn mới không phải sửa hub.
- **AOA** thay vì gadget FunctionFS: không cần root ở cả hai phía.
- **Chỉ USB giữa phone và HU**, không dùng mạng.
- **HU giữ kết nối bằng foreground service**: app ở nền bị đóng băng thì mất ping (đã gặp khi test).
- **Hành động phím ngữ nghĩa** thay vì keycode: một HU dùng được cho nhiều loại nguồn.

## 8. Kết quả đo

| Ngày | Gì | Kết quả |
|---|---|---|
| 2026-12-20 | Phone 2 chuyển phone 1 sang AOA | Được: `22d9:2765` → `18d1:2d01` trong ~0,6 s (AOA protocol 2) |
| 2026-12-20 | `HU_HELLO`/`HUB_HELLO` qua AOA | Được |
| 2026-12-20 | Ping qua lại với màn test là activity | Đứt sau ~8 s khi app HU xuống nền (bị đóng băng). Chuyển phía HU sang foreground service. |
| 2026-12-20 | Link HU là foreground service, app HU ở nền 1 phút | Ổn định; ping khứ hồi 1,5–4,7 ms (trung vị 2,6 ms); lần ghi chậm nhất ~1 ms |
| 2026-12-20 | Link đứt mà cáp vẫn cắm (app HU bị tắt, hub bị cài lại) trên CPH1912 (MediaTek) | Accessory của phone kẹt: ghi phone → HU treo mãi, chuyển AOA lại cũng không làm phone rời bus. Phải cho phone rời bus (`setprop sys.usb.config none`, cần root) hoặc rút cáp. Hub tự làm việc này khi HU im 5 s. |
| 2026-12-20 | CarPlay từ DiPlay (phone 1) lên phone 2 qua hub, H.264, màn báo 1280 × 590 | Được: hình đầy màn, 25–30 fps khi có chuyển động (màn tĩnh 0,2–5 fps) |
| 2026-12-20 | Bitrate trên cáp | Hình 4–10 Mbit/s khi chuyển động, 0,1–0,5 Mbit/s khi tĩnh; nhạc PCM 48 kHz stereo ~1,5 Mbit/s; không bỏ khung nào |
| 2026-12-20 | Ping HU ⇄ hub khi đang chạy CarPlay | Khứ hồi 0,9–1,6 ms |
| 2026-12-20 | Trễ trên HU, nhận khung → hiện (phone 2) | ~42 ms với decoder mặc định; ~8,7 ms với decoder độ trễ thấp (`KEY_LOW_LATENCY`, khoá `vendor.qti-ext-dec-*` của Qualcomm) |
| 2026-12-20 | Mở nguồn → CarPlay chạy (iPhone đã ở gần) | ~4–5 s |
| 2026-12-20 | Lỗi đã gặp | `setNightMode` của DiPlay gọi mạng trên main thread → phiên CarPlay đóng liên tục (đã chuyển sang luồng riêng). DiPlay báo "Connecting" khi phiên đã chạy → HU từng xoá hình (nguồn bỏ trạng thái này khi phiên đang chạy, HU không reset hình theo trạng thái). Lệnh `forceKeyFrame` gửi iPhone trên main thread khi HU xin keyframe (mở lại app HU từ nền) → phiên đóng và nối lại 3–5 s (đã chuyển sang luồng riêng) |
| 2026-12-20 | App HU xuống nền rồi mở lại | Tiếng chạy tiếp khi ở nền; mở lại thì hình về sau ~0,2 s (một keyframe), phiên không đứt |

## 9. open-headunit làm nguồn thứ hai (đã code, chưa chạy thử trên máy)

Trạng thái: open-headunit có `RelaySourceService` (`app/.../openheadunit/relay/`) và bản chép thư viện `relay`. Build, lint và test đơn vị đã qua; chưa chạy thật trên hai phone. Cách làm: khi HU chọn Android Auto và gửi `DISPLAY_CAPS`, service đặt màn HU làm màn của phiên (`RelayBridge`), rồi khởi động kết nối Android Auto sẵn có của app (kiểu người dùng đã cài: không dây, Nearby, USB host) không mở màn chiếu trên phone. Hình chính đi thẳng từ `AapVideo` sang HU không giải mã; PCM audio đi thẳng từ `AapAudio` (ép PCM, không AAC); touch, phím và ngày/đêm của HU thành input Android Auto; `KEYFRAME_REQUEST` thành nudge video focus, rồi một vòng nhả/lấy lại focus nếu chưa có keyframe.


- open-headunit thêm service lọc action `com.shilapi.relay.SOURCE` và chép thư viện `relay`. Hub tự thấy nó.
- Chế độ relay: chạy bằng service, gửi NAL video và PCM vào phiên thay vì đưa vào decoder; nhận `TOUCH`/`KEY` và ánh xạ sang Android Auto.
- Khi bắt đầu phiên, open-headunit xin keyframe (VideoFocus).
- HU thêm thanh chọn nguồn **CarPlay | Android Auto** từ danh sách trong `HUB_HELLO`. Người lái tự chọn; hub dừng nguồn cũ rồi mở nguồn mới. Không chuyển tự động, không trộn tiếng.
