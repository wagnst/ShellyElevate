# Foreground watchdog (auto-start and stay on top)

On some wall displays the stock Shelly app cannot be removed and always wins
the HOME button, so ShellyElevate can end up buried after a reboot. Verified on
a Wall Display X1i with Stargate firmware 2.7.4:

- `cloud.shelly.stargate` is the Device Owner and runs as the system uid; it
  can be neither removed (`dpm remove-active-admin` refuses for a DO) nor
  disabled (`pm disable-user` fails with "Cannot disable a protected package").
- Its splash activity declares HOME with priority 1000 and out-resolves any
  other launcher.
- Root is unavailable (production build, locked bootloader), so nothing about
  that state can be changed.

The only reliable no-root answer is to assert ShellyElevate to the foreground:
at boot and whenever another package takes the screen. That is what the
foreground watchdog inside the kiosk service does — it polls the current
foreground app and brings ShellyElevate back when something else is on top.

## Setup (once per device, and again after a firmware OTA)

Two adb-granted permissions are required:

- **Usage access** (`GET_USAGE_STATS`) — to know which app is in the
  foreground. Without it the watchdog stays completely inactive, so plain
  installs behave exactly as before.
- **Draw over other apps** (`SYSTEM_ALERT_WINDOW`) — Android 10+ silently
  drops activity starts from the background; holding this permission is the
  no-root exemption that allows them.

```bash
./tools/setup-watchdog.sh <adb-serial>
```

The script grants both and launches the app once (so it leaves stopped state
and the boot receiver arms). An OTA can reset the appops — re-run the script
after firmware updates.

## Settings

| Key | Type | Default | Meaning |
|---|---|---|---|
| `foregroundWatchdog` | bool | `true` | enable the foreground check (inert without usage access) |
| `foregroundWatchdogIntervalSeconds` | int | `3` | poll interval, minimum 1 |

Both are in the settings UI next to Lite Mode and on the `/settings` HTTP API.
Lite mode disables the watchdog like it disables the other kiosk behavior.

## Reaction time and the stock overlay pill

When the stock app is foregrounded and then sits on screen for a few seconds
before being displaced, its firmware (2.6.0+ on modern devices) arms a floating
"return to Shelly" overlay pill that stays visible afterwards. There is no
documented way to disable that overlay, and the stock app cannot be killed
without root — but it does not arm when it is covered quickly, which is why
the boot path stays clean.

The watchdog therefore reacts on two triggers: the regular poll, and an
instant boost whenever the app's own window loses focus (pushed by Android
within ~100ms of a takeover). With the boost, a takeover is answered in well
under a second, mirroring the pill-free boot ordering instead of waiting out
the poll interval.

## Behavior details

- The check reads the last foreground transition from `UsageStatsManager`
  (10 second lookback, state carried between polls) — cheap enough for an
  always-on panel.
- The app's own screens (dashboard, settings, screensavers) never trigger it.
- `com.android.settings` is exempt so system permission screens stay usable;
  disable the watchdog over adb/HTTP if you ever need to park another app on
  screen for longer.
- Missing permissions are reported once in logcat (with the exact adb command
  to fix them) and rechecked every minute — no crash loops, no log spam.
- Verify after a reboot with
  `adb shell dumpsys window | grep -i mCurrentFocus` — expect
  `me.rapierxbox.shellyelevatev2/.MainActivity`.
