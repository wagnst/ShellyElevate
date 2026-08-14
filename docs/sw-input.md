# SW input (external switch / push-button)

The mounting base has an SW screw terminal for an external wall switch or
push-button. Stock firmware couples it to the relay with an "Input Type:
Button/Switch" setting; ShellyElevate does the same, locally on the device —
no MQTT broker or Home Assistant round-trip involved, and the input keeps
working while the screensaver or the settings screen is open.

## Modes

Set per input under Settings → "External switch input (SW)", or via the
`swInputMode0` key in the settings API.

| Value | Mode | Relay | Reported |
|---|---|---|---|
| 0 | Detached | never touched | PRESS/RELEASE per edge, JS event per press |
| 1 | Button (default) | toggles on every press | PRESS/RELEASE + press gestures |
| 2 | Switch, edge | toggles on every flip | PRESS/RELEASE per edge |
| 3 | Switch, follow | tracks the contact position | PRESS/RELEASE per edge |

- **Button** is for momentary push-buttons (tasters): the relay toggles the
  moment the button is pressed. Gestures are published like the capacitive
  buttons: `short`/`long`/`double`/`triple` on `shellyelevatev2/<id>/button/100`.
- **Switch (edge)** is for toggle switches when the relay is also switched from
  the dashboard or HA: every flip changes the relay state, no flip is wasted.
- **Switch (follow)** forces the relay to the contact position on every change
  (stock wording: "the position of the switch corresponds to the output").
  Until the first flip after boot the relay and the switch can disagree — the
  contact level is only known once it changes.
- **Detached** is the behavior of previous ShellyElevate versions: events are
  reported, the relay is not touched.

## Settings keys

| Key | Type | Default | Meaning |
|---|---|---|---|
| `swInputMode0` | int | `1` | see the mode table above |
| `swInputRelayMap0` | int | `0` | relay index driven by the input, `-1` = none |
| `swInputInvert0` | bool | `false` | invert the contact level (NC wiring) |

On models with a second input the keys are `swInputMode1` and so on. Changes
apply immediately, no restart needed.

```bash
# read all settings
curl http://<ip>:8080/settings
# switch input 0 to switch-edge mode driving relay 0
# (the json content type is required or the server rejects the body)
curl -X POST -H "Content-Type: application/json" \
  http://<ip>:8080/settings -d '{"swInputMode0":2,"swInputRelayMap0":0}'
# current input state; state is null until the first edge after app start
curl "http://<ip>:8080/device/input?num=0"
```

## MQTT

- `shellyelevatev2/<id>/switch_state` gets `PRESS` on contact close and
  `RELEASE` on contact open in every mode. Previous versions only ever sent
  `PRESS`, which left the Home Assistant binary_sensor stuck on.
- In button mode, press gestures go to `shellyelevatev2/<id>/button/100` and a
  matching HA event entity is announced via discovery.
- On every (re)connect the current level is re-published so HA stays in sync.

## JavaScript bridge

`onButtonPressed(100 + input)` fires once per press in detached and button
mode (on the press edge now, previously on release), and on every edge in the
two switch modes.

## Upgrading note

Previously the SW input never controlled the relay. The default is now
**Button** driving relay 0, matching stock firmware: an external taster
toggles the light out of the box, even without MQTT or Home Assistant. If you
used the input purely as a sensor for automations, set `swInputMode0` to `0`
(Detached) to keep the old behavior.
