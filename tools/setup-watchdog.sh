#!/usr/bin/env bash
# Arm the foreground watchdog on a wall display over adb.
# Grants the two appops the watchdog needs (usage access to see the top app,
# draw-over-apps so background activity starts are allowed on android 10+) and
# launches the app once so it leaves stopped state and the boot receiver arms.
# Usage: ./setup-watchdog.sh <adb-serial>
# Re-run after a firmware OTA: an update can reset the appops and put the app
# back into stopped state.

set -uo pipefail

DEV="${1:?usage: setup-watchdog.sh <adb-serial>}"
PKG=me.rapierxbox.shellyelevatev2

adb -s "$DEV" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
adb -s "$DEV" shell appops set "$PKG" GET_USAGE_STATS allow
adb -s "$DEV" shell am start -n "$PKG/.MainActivity"

echo "watchdog armed on $DEV; verify after a reboot with:"
echo "  adb -s $DEV shell dumpsys window | grep -i mCurrentFocus"
