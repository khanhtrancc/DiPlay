# Quá trình test dongle CarPlay

Ghi lại máy đã dùng, script, cách chạy lại và diễn biến. Chi tiết giao thức ở [PROTOCOL.md](PROTOCOL.md).

## 1. Thiết bị

### Điện thoại Android (đóng vai đầu xe)

| Mục | Giá trị |
|---|---|
| Máy | Xiaomi `2510DPC44G` (device `annibale`), SoC SM8750 |
| Android | 17 (SDK 37), build `CP2A.260605.016` |
| Kernel | `6.6.118-android15-8-g0908354dac1b-ab16143355-4k` |
| Root | KernelSU (`ksud 3.4.2`), SELinux Enforcing |
| UDC | `a600000.dwc3` |
| Role switch | `/sys/class/usb_role/a600000.ssusb-role-switch/role` |
| Gadget dùng | `/config/usb_gadget/g2` (gadget trống có sẵn); `g1` là gadget của hệ thống |
| Kết nối PC | adb qua Wi-Fi (cổng USB đang cắm dongle) |
| App | `com.shihab.diplay.hudtest`, `0.2.21-hud-test` (versionCode 40), bản debug |
| Quyền đã cấp | `ACCESS_LOCAL_NETWORK`, `RECORD_AUDIO` |

### Dongle

AIBox / smartlinkBox, tên `AIBox-BT-013E`. Giả lập iPhone `05AC:12A8` khi iPhone đã nối không dây.

### PC

Windows 11, Git Bash, Android SDK ở `%LOCALAPPDATA%\Android\Sdk`, NDK `29.0.14206865`, JDK 25.

### Đích cuối (chưa chạy được)

Đầu Camry TS8: Android 6.0, kernel 3.10, **không root**. Đường gadget này không chạy được trên đó.

## 2. Script

| File | Chạy ở | Việc |
|---|---|---|
| `run.sh <log-dir> [giây=600]` | PC (Git Bash) | Tắt `CarPlayHostActivity`, reset USB, dựng gadget, chạy `cpbridge`, mở test activity |
| `stop.sh` | PC | Dừng `cpbridge`, trả role `host`, bật lại `CarPlayHostActivity` |
| `android/setup.sh` | điện thoại (root) | Biến `g2` thành iAP2 FunctionFS + CDC-NCM |
| `android/cpbridge.c` | điện thoại (root) | 0x51, đổi role, cầu FunctionFS ⇄ TCP 19876, cấu hình `usb0`, ghi `cp.pcap` 40 s |
| `android/cpswitch.c`, `cpswitch2.c`, `hu_probe.sh` | điện thoại | công cụ cũ / dò đầu xe |
| `usb_tests.py`, `descriptors.py` | PC (venv) | gửi lệnh USB trực tiếp tới dongle, xem [README.md](README.md) |
| `decode_airplay.py <logcat.log>` | PC (venv) | giải mã binary plist AirPlay trong logcat |

Test activity: `mobile/src/debug/java/com/shilapi/xcertplay/dongle/DongleBridgeTestActivity.kt`
(mở bằng `com.shihab.diplay.hudtest/com.shilapi.xcertplay.dongle.DongleBridgeTestActivity`; extra `port`, `iface`).

## 3. Chạy lại từ đầu

### 3.1 Build và cài (một lần, PowerShell tại thư mục repo)

```powershell
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=C:/tmp"
```

```powershell
.\gradlew.bat :mobile:assembleDebug
```

```powershell
adb install -r mobile\build\outputs\apk\debug\mobile-debug.apk
```

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe" --target=aarch64-linux-android29 -static -O2 -o dongle\results\raw\cpbridge dongle\android\cpbridge.c
```

```powershell
adb push dongle\results\raw\cpbridge /data/local/tmp/cpbridge
```

```powershell
adb push dongle\android\setup.sh /data/local/tmp/setup.sh
```

```powershell
adb shell "su -c 'chmod 755 /data/local/tmp/cpbridge'"
```

`/data/local/tmp` có thể bị xóa, khi đó push lại.

### 3.2 Mỗi lần test (Git Bash)

1. Cắm dongle vào điện thoại, **mở khóa màn hình** và giữ sáng.
2. Chạy:

```sh
dongle/run.sh /c/tmp/dongle-log
```

3. Cho iPhone nối với dongle (bật Siri trên iPhone, nếu không CarPlay báo "Not Available").
4. Xem log: `adb logcat -s DongleBridge:* xcertplay-usb:*`
5. Xong thì:

```sh
dongle/stop.sh
```

Bỏ qua bước 5 thì nút "connect USB" của app sẽ làm văng app, vì activity của nó đang bị tắt.

### 3.3 Dấu hiệu thành công theo thứ tự

| Log | Ý nghĩa |
|---|---|
| `bridge.log`: `0x51 role switch … -> 0`, `ep0 event ENABLE` | USB xong |
| `*** MFi AUTHENTICATION SUCCEEDED ***` | iAP2 xong |
| `*** SENT CarPlayStartSession` | đã mời |
| `*** AirPlay session active ***` | mạng + pairing xong |
| `*** video frame rendered ***` | có hình (lần đầu là màn chờ của dongle, lần hai là CarPlay) |
| `SETUP stream type=100`, `decrypted=100 authFailures=0` | có tiếng |

Phiên 12:35: từ mở activity đến hình CarPlay khoảng 5 giây.

### 3.4 Thu dữ liệu

```sh
adb logcat -d -v threadtime -s DongleBridge:* xcertplay-usb:* > logcat.log
adb shell "su -c 'cp /data/local/tmp/cp.pcap /data/local/tmp/cp-copy.pcap; chmod 644 /data/local/tmp/cp-copy.pcap'"
adb pull /data/local/tmp/cp-copy.pcap usb0.pcap
dongle/.venv/Scripts/python.exe -I dongle/decode_airplay.py logcat.log > airplay.txt
```

Bản gốc của phiên tham chiếu nằm ở `results/raw/20261215-123530-*` (`logcat`, `bridge`, `setup`, `airplay.txt`, `usb0.pcap`).
Thư mục này **không commit**: có ID điện thoại, tên bài hát, nhà mạng, dữ liệu pairing. Chỉ có trên PC test.
Logcat cắt dòng dài, nên `/info` và chứng chỉ không đầy đủ trong đó.

## 4. Diễn biến

### 2026-12-14: dò từ PC

Descriptor giống iPhone; `0x45`, `0x52` bị STALL; chỉ `0x53` trả lời; `0x51` được nhận. Chọn đường role switch.
Bảng chi tiết ở [README.md](README.md).

### Trước 2026-12-15: iAP2 qua cpbridge

Xong link, identification, MFi, `0x4301`; chưa có hình. Ghi ở [../dongle-carplay-test.md](../dongle-carplay-test.md).

### 2026-12-15: ra hình, cảm ứng, luồng tiếng

| Triệu chứng | Nguyên nhân | Sửa |
|---|---|---|
| iAP2 không có SYN | `CarPlayHostActivity` tự mở khi cắm USB và chiếm dongle | `pm disable` trong lúc test |
| `mkdir g3: Out of memory` | driver gadget Xiaomi không tạo lại được gadget đã xóa (đến khi reboot) | dùng `g2`, không bao giờ `rmdir` |
| `cpbridge` thoát ngay | `system()` làm `read` FunctionFS trả `EINTR` | thử lại khi `EINTR` |
| bind AirPlay `EADDRNOTAVAIL` | kernel bỏ `fe80::2` khi link lên | `keep_addr_on_down` + thêm lại |
| TCP SYN không có SYN-ACK | netd để route `usb0` ở bảng 1000+ifindex | `ip -6 rule` |
| Phiên đứt sau vài giây | dongle đóng stream màn chờ trước TEARDOWN | `CarPlayMediaEngine` chờ 1 s |
| `pkill cpbridge` treo | FunctionFS unbind kẹt với SIGTERM | `pkill -9` |
| Không có stream audio | app khai 48 kHz, không micro | khai 44,1 kHz + micro |
| Không chạy gì khi điện thoại khóa | app bị đóng băng | mở khóa trước |

Kết quả cuối ngày:

| Tính năng | Trạng thái |
|---|---|
| Hình CarPlay 1280×720 | chạy |
| Cảm ứng | chạy |
| Nhạc | dongle gửi, điện thoại phát (`dumpsys` thấy AudioTrack chạy); chưa xác nhận rõ bằng tai. Âm lượng media máy lúc đó 23/150 |
| Metadata bài hát, nhà mạng | nhận được qua iAP2 |
| Micro, Siri, gọi điện | chưa thử (app chưa bật thu tiếng) |
| Nút bấm, ngày/đêm, dẫn đường | chưa thử |
| Kết nối lại tự động | chưa có |

### Kiểm tra build và unit test (2026-12-15)

- `:mobile:lintDebug`, `:home:lintDebug`, `:maphost:lintDebug`, `assembleDebug`: qua.
- `:shared`, `:home` unit test: không có lỗi.
- `:common:testDebugUnitTest`: 11/1575 test lỗi. Lỗi **có sẵn**: cùng 11 tên khi trả `CarPlayMediaEngine.kt` về `HEAD`.
- Sau đó chỉ đổi cấu hình audio trong test activity; đã `assembleDebug` lại, chưa chạy lại lint.

## 5. Lưu ý trên máy test

- Entry `android_usb` trong sysfs bị hỏng từ lúc thử `g3`; **reboot điện thoại** để khôi phục.
- `cpbridge` tự thoát sau số giây truyền cho `run.sh`.
- `tcpdump` trong `cpbridge` chỉ để debug (40 giây), nên bỏ khi đưa vào app.
