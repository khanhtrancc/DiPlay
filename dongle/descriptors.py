"""Read raw USB descriptors of the device on a root-hub port via the Windows hub IOCTLs.

Works without replacing the device driver. Usage: descriptors.py [vid:pid]
"""
import ctypes
import ctypes.wintypes as wt
import struct
import sys
import winreg

kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
setupapi = ctypes.WinDLL("setupapi", use_last_error=True)
cfgmgr = ctypes.WinDLL("cfgmgr32", use_last_error=True)

IOCTL_USB_GET_NODE_INFORMATION = 0x220408
IOCTL_USB_GET_NODE_CONNECTION_INFORMATION_EX = 0x220448
IOCTL_USB_GET_DESCRIPTOR_FROM_NODE_CONNECTION = 0x220410
GUID_HUB = "{f18a0e88-c30c-11d0-8815-00a0c906bed8}"

kernel32.CreateFileW.restype = wt.HANDLE
kernel32.CreateFileW.argtypes = [wt.LPCWSTR, wt.DWORD, wt.DWORD, wt.LPVOID, wt.DWORD, wt.DWORD, wt.HANDLE]
kernel32.DeviceIoControl.argtypes = [wt.HANDLE, wt.DWORD, wt.LPVOID, wt.DWORD, wt.LPVOID, wt.DWORD,
                                     ctypes.POINTER(wt.DWORD), wt.LPVOID]


def hub_paths():
    """All hub device-interface paths, via CM_Get_Device_Interface_ListW."""
    import uuid
    g = uuid.UUID(GUID_HUB)
    guid = (ctypes.c_byte * 16).from_buffer_copy(g.bytes_le)
    size = wt.ULONG()
    cfgmgr.CM_Get_Device_Interface_List_SizeW(ctypes.byref(size), guid, None, 0)
    buf = ctypes.create_unicode_buffer(size.value)
    cfgmgr.CM_Get_Device_Interface_ListW(guid, None, buf, size.value, 0)
    return [p for p in ctypes.wstring_at(ctypes.addressof(buf), size.value).split("\0") if p]


def ioctl(h, code, inbuf, outsize):
    out = ctypes.create_string_buffer(outsize)
    n = wt.DWORD()
    ok = kernel32.DeviceIoControl(h, code, inbuf, len(inbuf), out, outsize, ctypes.byref(n), None)
    if not ok:
        raise OSError(ctypes.get_last_error(), f"ioctl {code:#x}")
    return out.raw[: n.value]


def get_descriptor(h, port, dtype, index=0, lang=0, length=4096):
    # USB_DESCRIPTOR_REQUEST: ULONG ConnectionIndex; SETUP_PACKET (8 bytes); UCHAR Data[]
    setup = struct.pack("<BBHHH", 0x80, 6, (dtype << 8) | index, lang, length)
    req = struct.pack("<I", port) + setup
    out = ioctl(h, IOCTL_USB_GET_DESCRIPTOR_FROM_NODE_CONNECTION, req + b"\0" * length, 12 + length)
    return out[12:]


def string(h, port, idx):
    if not idx:
        return ""
    try:
        d = get_descriptor(h, port, 3, idx, 0x0409, 255)
        return d[2:d[0]].decode("utf-16-le", "replace")
    except OSError:
        return "?"


CLASS = {0x02: "CDC", 0x0A: "CDC-Data", 0x06: "Image/PTP", 0x03: "HID", 0x01: "Audio", 0xFF: "Vendor"}


def dump_config(h, port, raw):
    i = 0
    while i < len(raw):
        ln, ty = raw[i], raw[i + 1]
        d = raw[i:i + ln]
        if ty == 2:
            total, nif, val, si, attr, mp = struct.unpack("<HBBBBB", d[2:9])
            print(f"  CONFIG {val}: {nif} interfaces, total={total}, attr={attr:#x}, maxpower={mp*2}mA '{string(h, port, si)}'")
        elif ty == 4:
            num, alt, neps, cls, sub, proto, si = struct.unpack("<BBBBBBB", d[2:9])
            print(f"    IF {num} alt {alt}: class {cls:#04x}({CLASS.get(cls,'')}) sub {sub:#04x} proto {proto:#04x}"
                  f" eps={neps} '{string(h, port, si)}'")
        elif ty == 5:
            addr, attr, mps, interval = struct.unpack("<BBHB", d[2:7])
            kind = ["CTRL", "ISO", "BULK", "INT"][attr & 3]
            print(f"      EP {addr:#04x} {'IN ' if addr & 0x80 else 'OUT'} {kind} mps={mps} interval={interval}")
        elif ty == 0x0B:
            first, cnt, cls, sub, proto = struct.unpack("<BBBBB", d[2:7])
            print(f"    IAD: interfaces {first}..{first+cnt-1} class {cls:#04x} sub {sub:#04x}")
        elif ty == 0x24:
            print(f"      CS_INTERFACE subtype {d[2]:#04x}: {d.hex()}")
        else:
            print(f"      desc type {ty:#04x}: {d.hex()}")
        i += ln if ln else len(raw)


def main():
    want = sys.argv[1].lower() if len(sys.argv) > 1 else None
    for path in hub_paths():
        h = kernel32.CreateFileW(path, 0x40000000, 2, None, 3, 0, None)
        if h in (None, wt.HANDLE(-1).value):
            continue
        try:
            info = ioctl(h, IOCTL_USB_GET_NODE_INFORMATION, b"\0" * 76, 76)
            nports = info[4 + 2]  # USB_HUB_DESCRIPTOR.bNumberOfPorts
            for port in range(1, nports + 1):
                req = struct.pack("<I", port) + b"\0" * 60
                try:
                    ci = ioctl(h, IOCTL_USB_GET_NODE_CONNECTION_INFORMATION_EX, req, 64)
                except OSError:
                    continue
                dd = ci[4:22]
                status = struct.unpack("<I", ci[31:35])[0] if len(ci) >= 35 else 0
                if dd[0] != 18:
                    continue
                vid, pid, bcd = struct.unpack("<HHH", dd[8:14])
                tag = f"{vid:04x}:{pid:04x}"
                if want and tag != want:
                    continue
                print(f"\n=== {path}\n port {port}: {tag} bcdDevice={bcd:#06x} usb={struct.unpack('<H', dd[2:4])[0]:#06x}"
                      f" class={dd[4]:#04x} mps0={dd[7]} configs={dd[17]}")
                print(f"  manufacturer='{string(h, port, dd[14])}' product='{string(h, port, dd[15])}'"
                      f" serial='{string(h, port, dd[16])}'")
                for c in range(dd[17]):
                    try:
                        raw = get_descriptor(h, port, 2, c)
                        dump_config(h, port, raw)
                    except OSError as e:
                        print(f"  config {c}: error {e}")
        finally:
            kernel32.CloseHandle(h)


if __name__ == "__main__":
    main()
