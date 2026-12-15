# Read-only probe of an Android head unit's USB stack, runs as the adb shell user (no root).
# Usage from PC:  adb shell sh < android/hu_probe.sh > results/<time>-hu_probe.log
echo "== identity"; getprop ro.product.model; getprop ro.build.fingerprint; uname -a; id
echo "== usb properties"; getprop | grep -iE "usb|otg|adb|gser"
echo "== android_usb gadget (kernel 3.10)"
for f in /sys/class/android_usb/android0/*; do [ -f "$f" ] && echo "$f = $(cat $f 2>&1 | head -c 300)"; done
ls -l /sys/class/android_usb/android0/ 2>&1
ls /sys/class/android_usb/ 2>&1
echo "== configfs / functionfs"; ls -ld /config/usb_gadget /dev/usb-ffs /dev/usb-ffs/* 2>&1; grep -E "configfs|functionfs" /proc/filesystems /proc/mounts
echo "== otg / role switch sysfs"
for p in /sys/class/usb_role /sys/class/dual_role_usb /sys/devices/*/*otg* /sys/devices/*/*usb* /sys/bus/platform/drivers/*usb* /sys/bus/platform/drivers/*otg* /sys/bus/platform/drivers/musb*; do [ -e "$p" ] && ls -l "$p" 2>&1; done
find /sys -maxdepth 6 \( -iname "*otg*" -o -iname "*role*" -o -iname "*usb_mode*" -o -iname "*host_mode*" -o -iname "*vbus*" \) 2>/dev/null | head -60 | while read f; do echo "$(ls -ld $f) :: $( [ -f $f ] && cat $f 2>&1 | head -c 120)"; done
echo "== kernel config"; (zcat /proc/config.gz 2>&1 || cat /proc/config.gz 2>&1) | grep -E "USB_(GADGET|CONFIGFS|F_|FUNCTIONFS|OTG|MUSB|DWC|ANDROID|G_ANDROID|NET2|ETH)|NCM|RNDIS" | head -60
echo "== usb devices seen as host"; ls /dev/bus/usb/* 2>&1; for d in /sys/bus/usb/devices/*; do [ -f $d/idVendor ] && echo "$d $(cat $d/idVendor):$(cat $d/idProduct) $(cat $d/product 2>/dev/null)"; done
echo "== svc usb"; svc usb 2>&1 | head -20
echo "== logs"; dmesg 2>&1 | grep -iE "usb|otg|gadget|musb|role" | tail -60
