# Test dongle CarPlay từ PC

Giao thức: [PROTOCOL.md](PROTOCOL.md). Quá trình test trên điện thoại: [TESTING.md](TESTING.md).

Thư mục này chứa script, kết quả và ghi chú để test giao tiếp với dongle CarPlay (AIBox / smartlinkBox) trực tiếp từ PC Windows.
Mục tiêu: hiểu dongle trả lời những lệnh USB nào trước khi chạy trên đầu Android Camry TS8.

## Nội dung

| Đường dẫn | Dùng để |
|---|---|
| `descriptors.py` | Đọc toàn bộ USB descriptor qua IOCTL của hub. Không cần đổi driver. |
| `usb_tests.py` | Gửi lệnh tới dongle qua libusb: `info`, `mode` (0x45), `carplay` (0x52), `usbmux`, `probe`, `setconfig`, `roleswitch` (0x51). Cần WinUSB. |
| `results/` | Log mỗi lần chạy, tên `YYYYMMDD-HHMMSS-<test>.log`. |
| `android/` | Mã nguồn công cụ chạy trên đầu Android có root (`cpbridge.c`, `cpswitch*.c`, `setup.sh`), chép từ lần test trước. Xem `../dongle-carplay-test.md`. |
| `.venv/` | Môi trường Python (không commit). |

## Chuẩn bị

Script Python luôn chạy trong venv của thư mục này.

```powershell
cd D:\Projects\refs\DiPlay\dongle
py -3 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
```

### Cài WinUSB cho dongle (cần cho `usb_tests.py`)

Driver mặc định của Windows (`usbccgp`) không cho gửi vendor request hay chọn configuration.

1. Cắm dongle và chờ iPhone kết nối không dây, để dongle hiện là `iPhone` (05AC:12A8).
2. Mở Zadig (zadig.akeo.ie), bật Options > List All Devices.
3. Chọn thiết bị `iPhone` có USB ID `05AC 12A8` và **không** có `MI_00`, tức thiết bị cha.
4. Chọn `WinUSB` rồi bấm Install (cần quyền admin).

Gỡ: Device Manager > thiết bị > Uninstall device, tick xóa driver, rồi cắm lại.

## Cách chạy

```powershell
.\.venv\Scripts\python.exe -I descriptors.py 05ac:12a8
.\.venv\Scripts\python.exe -I usb_tests.py info
.\.venv\Scripts\python.exe -I usb_tests.py mode
.\.venv\Scripts\python.exe -I usb_tests.py carplay
.\.venv\Scripts\python.exe -I usb_tests.py usbmux --config 3
.\.venv\Scripts\python.exe -I usb_tests.py roleswitch
```

`usb_tests.py` tự ghi log vào `results/`.
`descriptors.py` in ra màn hình. Muốn lưu thì chuyển hướng: `> results\<thời gian>-descriptors.log`.
`roleswitch` làm dongle chuyển sang USB host và rời khỏi PC. Chạy bước này cuối cùng, rút ra cắm lại để quay về.

## Phần cứng

- Dongle khi chưa có iPhone: MTP `smartlinkBox` (2717:FF40, bus name `AIBox-BT`, serial `LY0123456789`).
  Trên bộ nhớ MTP có `btapp.db`, `btapp.bk`, `ly_linktype_aa` (bản sao ở `C:\Users\khanhtran\Downloads\CamryTS8\DongleDisk`).
- Dongle khi iPhone đã ghép không dây: ngắt rồi cắm lại dưới dạng **iPhone giả lập** 05AC:12A8, bcdDevice 0x0901, serial bằng USB identifier của iPhone thật (`18091ea7…`).
- Đầu TS8: Android 6.0 (API 23), SP9832A, kernel 3.10, **không root**. Chi tiết ở `C:\Users\khanhtran\Downloads\CamryTS8\thong_tin_dau_TS8.md`.
  Vì không root, đường role switch 0x51 + FunctionFS gadget (cần configfs) khó dùng trên đầu này.
  Đường chế độ host của `IphoneUsbHost.kt` (0x45, 0x52, USBMUX) là đường cần test trước.

## Kết quả

### 2026-12-14: descriptor và libusb chưa có WinUSB

Log: `results/20261214-174455-info.log`, `results/20261214-174456-mode.log`, `results/*-descriptors.log`.

- Descriptor giống iPhone thật, 4 configuration:
  1. `PTP`
  2. `iPod USB Interface`: Audio control, Audio streaming (ISO IN 0x81), HID (INT IN 0x83). Có thể là iAP qua HID.
  3. `PTP + Apple Mobile Device`: PTP, USBMUX ff/fe/02 (bulk 0x02/0x82, mps 64)
  4. `PTP + Apple Mobile Device + Apple USB Ethernet`: thêm ff/fd/01 với alt 1 và 2 (bulk 0x05/0x86, mps 512)
- Windows đang dùng configuration 1. Chưa có configuration CarPlay (NCM), giống iPhone thật trước khi nhận 0x52.
- libusb đọc được descriptor, nhưng `0x45` và get-configuration báo `Entity not found` vì thiếu WinUSB.

### 2026-12-14: có WinUSB

Log: `results/20261214-1747*.log`, `results/20261214-174813-probe.log`, `results/20261214-174829-roleswitch.log`.

| Test | Kết quả |
|---|---|
| `info` | Đọc được string: `Apple Inc.` / `iPhone` / serial iPhone. Active configuration là 1. |
| `mode` (0x45) | STALL. Dongle không trả lời như iPhone thật (`3:3:3:0`). |
| `carplay` (0x52, index 4) | STALL. Không re-enumerate, vẫn 4 configuration. |
| `probe` (vendor IN 0x00..0xff, index 0 và 4) | Chỉ trả lời **0x53**, giá trị `01 00 00 00`. Mọi request khác STALL. |
| `usbmux` config 3 và 4 | Chưa test được: WinUSB/libusb trên Windows không đổi được configuration (`NotImplementedError`). |
| `setconfig` (SET_CONFIGURATION thô) | Cũng bị libusb chặn (`NotImplementedError`). |
| `roleswitch` (0x51, value 1) | **Nhận lệnh.** Dongle rời PC ngay, rồi tự cắm lại thành `05ac:12a8` sau khoảng 4–4.5 s vì PC không làm USB device. |

Kết luận:

- Dongle được làm cho đường **role switch**: `0x53` báo có hỗ trợ (giá trị 1), `0x51` được chấp nhận.
  Đường chế độ host của `IphoneUsbHost.kt` (0x45 rồi 0x52) không dùng được với dongle này.
- Sau 0x51, dongle chờ khoảng 4 s để thấy USB device (gadget iAP2 + NCM), nếu không thấy thì quay về làm iPhone giả.
  Bên Android phải bật gadget trong khoảng thời gian này. Ghi chú cũ đo được dongle gửi iAP2 detect khoảng 0.6 s sau khi gadget bật.
- Đầu TS8 không root, nên cần tìm cách bật USB device mode và gadget iAP2 + NCM trên đầu này (kernel 3.10, SPRD) mà không có configfs/root.
  Có thể là cơ chế riêng của ROM (TOPWAY có app CarPlay gốc?). Nên tìm trong `tmp/extracted` của ROM.

## Việc tiếp theo

1. USBMUX config 3/4: chỉ test được nếu đổi được configuration. Cần backend UsbDk (cài UsbDk, chạy libusb với `usbdk`) hoặc chạy trên Linux.
   Ưu tiên thấp, vì dongle không đi đường host mode.
2. Thử `0x53` với wValue/wIndex khác, và thử 0x51 với wValue khác 1, xem dongle có cách hành xử khác không.
3. Tìm trong ROM TS8 (`C:\Users\khanhtran\Downloads\CamryTS8\tmp\extracted`) xem có driver gadget, `init.*.usb.rc`, hay app CarPlay/iAP2 dùng role switch không.
   Đó là đường duy nhất để đầu không root làm USB device.
   Đã tra nhanh (2026-12-14): phân vùng system không có app CarPlay/iAP2; `build.prop` có `persist.usb.otg=0`, `sys.usb.gser.count=8`.
   `init.*.usb.rc` nằm trong ramdisk boot, không có trong ảnh system.
4. Dò USB stack của đầu TS8 qua adb, không cần root (cách bật USB debugging xem `CamryTS8\mat_khau_dau_TS8.md`):
   `adb shell sh < android/hu_probe.sh > results/<thời gian>-hu_probe.log`
5. Ghi kết quả mới vào mục "Kết quả".
