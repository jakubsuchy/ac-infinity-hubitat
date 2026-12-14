# ac-infinity-hubitat

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

Unofficial [Hubitat Elevation](https://hubitat.com) integration for **AC Infinity
room-to-room / through-wall fans**. It targets `devType 33` and is confirmed against an
**AC-TWT6** (`devCode 0VC13`, firmware 3.0.31).

> **Status: 0.1.0, early.** Scope is deliberately narrow: room-to-room fans only. UIS tent
> controllers and AI+ controllers are not supported. They use different `atType` enums and
> `modeAndSettingIdStr` manifests, so they need their own driver.

```mermaid
flowchart LR
    Hub[Hubitat] --> App["AC Infinity Connect<br/>(parent app)"]
    App -->|"HTTPS + token"| Cloud["acinfinityserver.com"]
    App -->|events| Fan["AC Infinity Room-to-Room Fan<br/>(child driver)"]
    Fan -->|commands| App
```

## Install

### Manual

1. **Drivers Code** → New Driver → paste [`drivers/acInfinityRoomToRoomFan.groovy`](drivers/acInfinityRoomToRoomFan.groovy) → Save.
2. **Apps Code** → New App → paste [`apps/acInfinityConnect.groovy`](apps/acInfinityConnect.groovy) → Save.
3. **Apps** → **+ Add User App** → **AC Infinity Connect**.
4. Enter the AC Infinity account email and password, pick a poll interval, press **Done**.

The app logs in, finds every `devType 33` device on the account, and creates a child device
per fan. Don't add a device by hand. A manually created device has no parent and no device
network ID, so it can't work. To force a re-scan, open the app and press **Done** again.

### Hubitat Package Manager

`packageManifest.json` is in HPM format. Add this repository URL as a custom source:

```
https://raw.githubusercontent.com/jakubsuchy/ac-infinity-hubitat/main/packageManifest.json
```

## What you get

| Capability | Attribute | Source field |
|---|---|---|
| `Switch` | `switch` | `powerState` |
| `SwitchLevel` | `level` (0-100%) | `onSpead` (1-10) × 10 |
| `TemperatureMeasurement` | `temperature` | `insideTemp` / 100 |
| custom | `speed` (0-10) | `onSpead` |
| custom | `mode` | `atType` |
| custom | `direction` (In / Out) | `toward` |
| custom | `toward` (0 / 1) | `toward` |
| custom | `outsideTemperature` | `outsideTemp` / 100 |
| custom | `statusText` | composed |

**Commands:** `on()`, `off()`, `refresh()`, `setSpeed(1-10)`, `setLevel(0-100)`,
`setDirection("In"|"Out")`, `setDirectionIn()`, `setDirectionOut()`,
`setMode("Manual"|"Temp Target"|"Timer"|"AI Differential")`.

### Why level and speed are separate

`SwitchLevel` is a capability-defined 0-100 scale, and Hubitat renders its command as
`Level to set (0 to 100)`. A driver can't relabel that.

So there are two ways in. `setLevel(n)` drives dashboard sliders across 0-100%, where 10%
maps to speed 1, 100% maps to speed 10, and 0 switches the fan off. `setSpeed(n)` uses the
fan's own 1-10 scale, where 0 also means off.

Keep automations on `setLevel` so sliders and other integrations behave normally. Reach for
`setSpeed` when you want to think in the device's units. The `speed` attribute reports the raw
device value either way.

### Choosing a direction

`toward` is binary on the device: `0` or `1`, not `1`/`2`. Which value is physically "In"
depends on how the unit is installed, so the driver ships a **Swap In/Out labels** preference.
`setDirectionIn()` and `setDirectionOut()` avoid the ambiguity entirely.

## Architecture

A parent app plus one child driver per fan. A standalone driver wouldn't hold up here.

| | Parent app | Child driver |
|---|---|---|
| Login, token, re-login | ✅ | No |
| Poll loop | ✅ | No |
| Discovery → child devices | ✅ | No |
| All HTTP | ✅ | No |
| Capabilities, attributes | No | ✅ |
| `on`/`off`/`setLevel`/… | No | ✅ (delegates to parent) |

The AC Infinity cloud is account-scoped. One login returns one token that covers every
device, and `devInfoListAll` returns the whole account in a single call. Credentials belong in
one place, and polling should happen once and fan out. Otherwise N fans become N tokens and N
sessions against a host with a reputation for flakiness.

## API contract notes

Packet capture established this, and a live unit confirmed it. AC Infinity doesn't document
any of it. Expect this section to break first.

**`atType` is not the UIS enum.** For room-to-room fans it reads
`0=Off, 1=Manual, 2=Temp Target, 3=Timer, 4=AI Differential`. On a Controller 69, `1` means
*off*. Here `1` means *running*. Never share the enum between families.

**`modeAndSettingIdStr` is keyed by the action, not the mode.**

| Action | idStr |
|---|---|
| any request that changes `powerState` | `[22]` (regardless of mode) |
| changing `toward` on its own | `[17]` |
| adjusting speed while already in Manual | `[18]` |
| entering Manual | `[16]` |
| entering Temp Target | `[16,19]` |
| entering Timer | `[16,21]` |
| entering AI Differential | `[16,20]` |

**A write must include 10 extra fields, or the API rejects it with a bare `999999`.** They are
`deviceColor`, `hOsc`, `vOsc`, `insidePort`, `outsidePort`, `insideType`, `outsideType`,
`isAdvTempTrigger`, `lkType` and `standardMode`.

**It must also omit 5 fields**, or it gets rejected the same way. Those are `portParamData`,
`secFucParams`, `sensorSettingStr`, `sensorTransBuffStr` and `subDeviceVersion`.

More quirks are handled in code. Success and failure arrive in the response body (`code`),
never in the HTTP status. `200` in the body means success. Both `999999` ("Operation failed") and
`100001` are failures returned on an HTTP 200. Endpoint paths are case-sensitive, so
`getdevModeSettingList` stays all lowercase after `/dev/` and the wrong casing returns a 404
rather than an error message. The login form field is `appPasswordl`, with a trailing **L**
that is a vendor typo. Passwords are truncated to 25 characters to mirror the mobile app. The
`token` header carries the `appId` from login, and `userId` carries that same value.

Writes are a `PUT` with every field in the query string, roughly 3 KB of URL. The payload gets
rebuilt from a fresh read every time, because the API works read-modify-write. One field needs
special care. `outsideTemp == -32768` is an int16 "no sensor attached" sentinel, and the code
filters it. Left alone it surfaces as -327.68 °C.

## Platform compatibility notes

Guardrails from a live hub. Each one is a hard compile or runtime failure.

- **No modifiers on script-level declarations.** `private static final String X = ...` is
  rejected. Use `@Field final` with `import groovy.transform.Field`.
- **2-argument `schedule` only.** `schedule(name, cron, handler)` throws
  `MissingMethodException`. Use `schedule(cron, handler)`.
- **No `return <expr>` in a `void` method.** The compiler rejects it outright.
- **Async HTTP callback shape varies by build.** `httpPost(params, "methodName")`,
  `asynchttpPost(params, "methodName")` and `httpPost(params) { resp -> }` all show up in the
  wild, and a build may have only one. The app negotiates per verb at runtime and logs
  `HTTP POST transport negotiated: <shape>`. If none work it logs the real signatures it found
  via `HTTP diag ...`.
- **Command inputs need a parameter list.** `command "setSpeed"` renders a bare button that
  passes `null`. `command "setSpeed", [[name:"speed", type:"NUMBER"]]` renders a field.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `Login failed: ... (code ...)` | Wrong password, or the 25-character truncation. |
| Child device never appears | Saving code doesn't run it; install the app via **Add User App**. If it logs `Driver not found`, the app's `addChildDevice` namespace and name must match the driver's `definition`. |
| `Write ... rejected (code 999999)` | One of the 10 required extra fields is missing, or one of the 5 unsent fields crept back in. |
| `Write ... rejected (code 100001)` | Wrong endpoint. This device needs `modeAndSetting`, not `addDevMode`. |
| 404 in logs | Endpoint casing. |
| `unrecognised atType N` | The device reports a mode this driver doesn't know. Check debug logging. |
| Fan reports success but doesn't move | The API can accept a write the device ignores. Check `powerState` and `curMode` on a fresh poll. |

Debug logging in both the app and the driver prints the exact payload and routing decision for
each write.

## Limits

The integration polls, because the API offers no subscriptions. One minute is the practical
floor.

Only `devType 33` is claimed. Humidity stays out of the table: `deviceInfo.humidity` reads `0`
on the tested unit, and publishing that would be a lie. The `power` field reports around 750
while running, but its scale is undocumented, so only `onSpead` is trusted for speed.

Timers and schedules aren't wired up yet. `schedStartTime`, `acitveTimerOff`, `onMinTime` and
`onMaxTime` all arrive in the payload with no entities behind them, and Temp Target mode is
missing its temperature setpoints. Display settings such as `backlightSwitch` and
`keytoneSwitch` need a separate code path, since they use a much smaller payload with idStr
`[32,33,37]`.

## Acknowledgements

This is a fresh Groovy implementation for Hubitat. Almost every protocol fact above still came
from someone else's reverse engineering.

- **[dalinicus/homeassistant-acinfinity](https://github.com/dalinicus/homeassistant-acinfinity)**
  (@dalinicus) is the Home Assistant integration this work started from. Its client, constants
  and `.bruno` API collection are the source for the endpoints and the authentication flow. The
  field names and most of the quirks above come from there too, including `appPasswordl`, the
  25-character truncation, case-sensitive paths and `minversion: 3.5`.
- **[PR #155, "Add support for room-to-room/through-wall fans (AC-TWT6, devType 33)"](https://github.com/dalinicus/homeassistant-acinfinity/pull/155)**
  by **[@tmeuze](https://github.com/tmeuze)** added sensors and metadata for `devType 33`,
  including the `insideTemp`/`outsideTemp` model and the `-32768` sentinel.
- **[PR #169, "Add support: Room-to-Room Fan (AC-TWT6) Controls"](https://github.com/dalinicus/homeassistant-acinfinity/pull/169)**
  by **[@tmeuze](https://github.com/tmeuze)** worked out the room-to-room control protocol
  through packet capture of the official app. The `RoomToRoomFanMode` enum, the
  `modeAndSettingIdStr` table, `RoomToRoomFanExtraKeys`, the unsent-keys list and the
  action-keyed idStr routing all come directly from that work.
- The `toward`, `atType` and `onSpead` field semantics were cross-checked against
  [prohand/gladys-acinfinity](https://github.com/prohand/gladys-acinfinity) and
  [keithah/homebridge-acinfinity](https://github.com/keithah/homebridge-acinfinity), which
  document the same cloud API.

AC Infinity, UIS and AC-TWT6 are trademarks of AC Infinity Inc. This project is unaffiliated
with AC Infinity and not endorsed by them. It talks to their undocumented cloud API, which can
change without notice and break this integration.

## License

Released under the [MIT License](LICENSE).

Copyright (c) 2026 Jakub Suchy. You can use, modify and redistribute this code, including
commercially, as long as the copyright notice and permission notice stay with it. There is no
warranty. See [LICENSE](LICENSE) for the full text.

