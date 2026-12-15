"""Talk to the CarPlay dongle (iPhone emulation 05ac:12a8) from the PC through libusb.

Needs the WinUSB driver on the dongle's composite parent (see README.md).
Each run writes its log to results/<date>-<time>-<test>.log.

    .venv/Scripts/python.exe usb_tests.py info
    .venv/Scripts/python.exe usb_tests.py mode
    .venv/Scripts/python.exe usb_tests.py carplay        # 0x52, then wait for re-enumeration
    .venv/Scripts/python.exe usb_tests.py usbmux [--config N]
    .venv/Scripts/python.exe usb_tests.py roleswitch     # 0x51: the dongle leaves the PC
"""
import argparse
import datetime
import pathlib
import struct
import sys
import time

import libusb_package
import usb.core
import usb.util

APPLE_VID = 0x05AC
HERE = pathlib.Path(__file__).resolve().parent
TIMEOUT_MS = 1000


class Tee:
    def __init__(self, path):
        self.file = open(path, "w", encoding="utf-8")
        self.path = path

    def __call__(self, msg=""):
        line = f"{datetime.datetime.now():%H:%M:%S.%f}"[:-3] + f"  {msg}"
        print(line, flush=True)
        self.file.write(line + "\n")
        self.file.flush()


def find(log, wait_s=0.0):
    backend = libusb_package.get_libusb1_backend()
    deadline = time.time() + wait_s
    while True:
        dev = usb.core.find(idVendor=APPLE_VID, backend=backend)
        if dev is not None or time.time() >= deadline:
            break
        time.sleep(0.25)
    if dev is None:
        log("no Apple (05ac) device found")
        return None
    log(f"found {dev.idVendor:04x}:{dev.idProduct:04x} bus={dev.bus} addr={dev.address} bcdDevice={dev.bcdDevice:#06x}")
    return dev


def describe(log, dev):
    try:
        log(f"  manufacturer={usb.util.get_string(dev, dev.iManufacturer)!r} product={usb.util.get_string(dev, dev.iProduct)!r}"
            f" serial={usb.util.get_string(dev, dev.iSerialNumber)!r}")
    except Exception as e:  # string reads fail when the driver blocks the device
        log(f"  strings unreadable: {e}")
    log(f"  configurations: {dev.bNumConfigurations}")
    for cfg in dev:
        log(f"  CONFIG {cfg.bConfigurationValue}: {cfg.bNumInterfaces} interfaces")
        for intf in cfg:
            log(f"    IF {intf.bInterfaceNumber} alt {intf.bAlternateSetting}: class {intf.bInterfaceClass:#04x}"
                f" sub {intf.bInterfaceSubClass:#04x} proto {intf.bInterfaceProtocol:#04x}")
            for ep in intf:
                log(f"      EP {ep.bEndpointAddress:#04x} attr={ep.bmAttributes:#04x} mps={ep.wMaxPacketSize}")
    try:
        log(f"  active configuration: {dev.get_active_configuration().bConfigurationValue}")
    except Exception as e:
        log(f"  active configuration unreadable: {e}")


def get_mode(log, dev):
    """usbmuxd's 0x45 request: 3:3:3:0 in the initial mode, 5:3:3:0 once a mode is set."""
    try:
        data = dev.ctrl_transfer(0xC0, 0x45, 0, 0, 4, TIMEOUT_MS)
        log(f"0x45 USB mode -> {':'.join(str(b) for b in data)} ({len(data)} bytes)")
        return bytes(data)
    except usb.core.USBError as e:
        log(f"0x45 USB mode -> error {e}")
        return None


def cmd_info(log, args):
    dev = find(log)
    if dev:
        describe(log, dev)


def cmd_mode(log, args):
    dev = find(log)
    if dev:
        get_mode(log, dev)


def cmd_carplay(log, args):
    """IphoneUsbHost.requestCarPlayReenumerationAsync: vendor IN 0x52, value 0, index 4, 1 byte."""
    dev = find(log)
    if not dev:
        return
    get_mode(log, dev)
    before = dev.bNumConfigurations
    try:
        data = dev.ctrl_transfer(0xC0, 0x52, 0, 4, 1, TIMEOUT_MS)
        log(f"0x52 CarPlay configuration request -> {bytes(data).hex()} ({len(data)} bytes)")
    except usb.core.USBError as e:
        log(f"0x52 CarPlay configuration request -> error {e}")
    usb.util.dispose_resources(dev)
    log("waiting for re-enumeration (up to 10 s)")
    time.sleep(1.5)
    dev = find(log, wait_s=10)
    if dev:
        log(f"configurations before={before} after={dev.bNumConfigurations}")
        describe(log, dev)
        get_mode(log, dev)


def usbmux_frame_ok(data):
    if len(data) < 12:
        return f"short reply {len(data)} bytes: {bytes(data).hex()}"
    proto, length, version = struct.unpack(">III", bytes(data[:12]))
    ok = proto == 0 and length == 20 and version == 2
    return f"proto={proto} length={length} version={version} -> {'OK' if ok else 'unexpected'}"


def cmd_usbmux(log, args):
    """Iap2UsbMuxHost.begin(): send the 20-byte version-2 packet, expect the same back."""
    dev = find(log)
    if not dev:
        return
    target = None
    for cfg in dev:
        for intf in cfg:
            if (intf.bInterfaceClass, intf.bInterfaceSubClass, intf.bInterfaceProtocol) == (0xFF, 0xFE, 0x02):
                if args.config is None or cfg.bConfigurationValue == args.config:
                    target = (cfg.bConfigurationValue, intf.bInterfaceNumber)
    if not target:
        log("no Apple USB Multiplexor interface (ff/fe/02) found")
        return
    cfg_value, if_num = target
    log(f"using config {cfg_value}, interface {if_num}")
    try:
        if dev.get_active_configuration().bConfigurationValue != cfg_value:
            dev.set_configuration(cfg_value)
            log(f"set_configuration({cfg_value}) ok")
    except usb.core.USBError as e:
        log(f"set_configuration({cfg_value}) -> error {e}")
        dev.set_configuration(cfg_value)
    usb.util.claim_interface(dev, if_num)
    intf = dev.get_active_configuration()[(if_num, 0)]
    ep_out = usb.util.find_descriptor(intf, custom_match=lambda e: usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_OUT)
    ep_in = usb.util.find_descriptor(intf, custom_match=lambda e: usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_IN)
    log(f"bulk OUT {ep_out.bEndpointAddress:#04x}, IN {ep_in.bEndpointAddress:#04x}")
    version = struct.pack(">IIIII", 0, 20, 2, 0, 0)
    n = ep_out.write(version, 2000)
    log(f"sent usbmux version packet ({n} bytes): {version.hex()}")
    for _ in range(5):
        try:
            data = ep_in.read(ep_in.wMaxPacketSize * 64, 3000)
        except usb.core.USBTimeoutError:
            log("no reply within 3 s")
            continue
        log(f"rx {len(data)} bytes: {bytes(data[:64]).hex()}")
        log(f"  {usbmux_frame_ok(data)}")
        if len(data) >= 12 and struct.unpack(">I", bytes(data[:4]))[0] == 0:
            break
    usb.util.release_interface(dev, if_num)


def cmd_roleswitch(log, args):
    """cpbridge.c: vendor OUT 0x51, value 1, index 0. The dongle should become USB host and drop off the PC."""
    dev = find(log)
    if not dev:
        return
    try:
        dev.ctrl_transfer(0x40, 0x51, 1, 0, None, TIMEOUT_MS)
        log("0x51 role switch -> accepted")
    except usb.core.USBError as e:
        log(f"0x51 role switch -> error {e}")
    usb.util.dispose_resources(dev)
    for i in range(20):
        time.sleep(0.5)
        backend = libusb_package.get_libusb1_backend()
        present = [f"{d.idVendor:04x}:{d.idProduct:04x}" for d in usb.core.find(find_all=True, backend=backend)
                   if d.idVendor in (APPLE_VID, 0x2717)]
        log(f"t+{(i + 1) * 0.5:.1f}s dongle ids on PC: {present or 'none'}")


def cmd_probe(log, args):
    """Vendor IN requests 0x00..0xff (value 0, index 0 and 4, 64 bytes): which ones the dongle answers."""
    dev = find(log)
    if not dev:
        return
    answered = 0
    for req in range(0x100):
        for index in (0, 4):
            try:
                data = dev.ctrl_transfer(0xC0, req, 0, index, 64, 300)
                answered += 1
                log(f"vendor IN {req:#04x} index {index}: {len(data)} bytes {bytes(data).hex()}")
            except usb.core.USBTimeoutError:
                log(f"vendor IN {req:#04x} index {index}: timeout")
            except usb.core.USBError:
                pass  # STALL: not supported
    log(f"{answered} vendor IN requests answered, the rest stalled")


def cmd_setconfig(log, args):
    """Raw standard SET_CONFIGURATION, since WinUSB refuses libusb's set_configuration()."""
    dev = find(log)
    if not dev:
        return
    value = args.config or 3
    try:
        dev.ctrl_transfer(0x00, 0x09, value, 0, None, TIMEOUT_MS)
        log(f"raw SET_CONFIGURATION({value}) -> accepted")
    except usb.core.USBError as e:
        log(f"raw SET_CONFIGURATION({value}) -> error {e}")
    try:
        data = dev.ctrl_transfer(0x80, 0x08, 0, 0, 1, TIMEOUT_MS)
        log(f"GET_CONFIGURATION -> {data[0]}")
    except usb.core.USBError as e:
        log(f"GET_CONFIGURATION -> error {e}")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("test", choices=["info", "mode", "carplay", "usbmux", "roleswitch", "probe", "setconfig"])
    p.add_argument("--config", type=int, help="usbmux: configuration value to use")
    args = p.parse_args()
    out = HERE / "results" / f"{datetime.datetime.now():%Y%m%d-%H%M%S}-{args.test}.log"
    out.parent.mkdir(exist_ok=True)
    log = Tee(out)
    log(f"test={args.test} args={vars(args)}")
    try:
        globals()[f"cmd_{args.test}"](log, args)
    except Exception as e:
        log(f"ERROR {type(e).__name__}: {e}")
        sys.exit(1)
    finally:
        log(f"log saved to {out}")


if __name__ == "__main__":
    main()
