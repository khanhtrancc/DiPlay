#!/usr/bin/env bash
# One end-to-end attempt from the PC (Git Bash): reset the phone's USB, rebuild gadget g2, start
# cpbridge and the test activity. usage: dongle/run.sh <log-dir> [seconds]
export MSYS_NO_PATHCONV=1
OUT=${1:?log directory}; SECONDS_UP=${2:-600}; mkdir -p "$OUT"
ROLE=/sys/class/usb_role/a600000.ssusb-role-switch/role
APP=com.shihab.diplay.hudtest
# DiPlay's own screen starts on USB attach and takes the dongle; stop.sh turns it back on.
adb shell "su -c 'pm disable $APP/com.shilapi.xcertplay.CarPlayHostActivity'"
adb shell am force-stop $APP
adb shell "su -c 'pkill -9 cpbridge; sleep 1; echo > /config/usb_gadget/g2/UDC; echo host > $ROLE'" >/dev/null 2>&1
sleep 6
adb shell "su -c 'sh /data/local/tmp/setup.sh'" >"$OUT/setup.log" 2>&1
adb logcat -c
(adb shell "su -c 'timeout $SECONDS_UP /data/local/tmp/cpbridge /dev/usb-ffs/iap2 19876'" >"$OUT/bridge.log" 2>&1 &)
sleep 1
adb shell am start -n $APP/com.shilapi.xcertplay.dongle.DongleBridgeTestActivity
