#!/usr/bin/env bash
# Ends a test started by run.sh: stops cpbridge, gives the phone's USB port back to host mode and
# re-enables DiPlay's own CarPlay screen, which run.sh disables.
export MSYS_NO_PATHCONV=1
adb shell "su -c 'pkill -9 cpbridge; sleep 1; echo > /config/usb_gadget/g2/UDC; echo host > /sys/class/usb_role/a600000.ssusb-role-switch/role'"
adb shell "su -c 'pm enable com.shihab.diplay.hudtest/com.shilapi.xcertplay.CarPlayHostActivity'"
