#!/system/bin/sh
# Turns the phone's empty spare configfs gadget g2 into a CarPlay accessory: iAP2 (FunctionFS) +
# CDC-NCM. Left unbound. Safe to run again.
# Never rmdir a gadget: Xiaomi's gadget driver then destroys the wrong android_usb device and every
# later mkdir fails with "Out of memory" until a reboot.
G=/config/usb_gadget/g2
FFS=/dev/usb-ffs/iap2
set -x
echo "" > $G/UDC 2>/dev/null
echo 0x1d6b > $G/idVendor
echo 0x0104 > $G/idProduct
echo 0x0200 > $G/bcdUSB
echo 0x0100 > $G/bcdDevice
mkdir -p $G/strings/0x409 $G/configs/b.1/strings/0x409
echo "DiPlay" > $G/strings/0x409/manufacturer
echo "DiPlay CarPlay" > $G/strings/0x409/product
echo "DIPLAY0001" > $G/strings/0x409/serialnumber
echo "CarPlay" > $G/configs/b.1/strings/0x409/configuration
echo 0xc0 > $G/configs/b.1/bmAttributes
echo 500 > $G/configs/b.1/MaxPower
mkdir -p $G/functions/ffs.iap2 $G/functions/ncm.cp
[ -e $G/configs/b.1/f1 ] || ln -s $G/functions/ffs.iap2 $G/configs/b.1/f1
[ -e $G/configs/b.1/f2 ] || ln -s $G/functions/ncm.cp $G/configs/b.1/f2
# Remount so ep0 is fresh for the next cpbridge.
umount $FFS 2>/dev/null
mkdir -p $FFS
mount -t functionfs iap2 $FFS
ls -la $FFS $G/configs/b.1
