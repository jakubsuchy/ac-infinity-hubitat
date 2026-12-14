# ac-infinity-hubitat

Unofficial [Hubitat Elevation](https://hubitat.com) integration for **AC Infinity
room-to-room / through-wall fans** — `devType 33`, confirmed against an **AC-TWT6**
(`devCode 0VC13`, firmware 3.0.31).

> **Status: 0.1.0, early.** Scope is deliberately narrow: room-to-room fans only.
> UIS tent controllers and AI+ controllers are **not** supported — they use entirely
> different `atType` enums and `modeAndSettingIdStr` manifests and need their own driver.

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
4. Enter your AC Infinity email and password, pick a poll interval, **Done**.

The app logs in, finds every `devType 33` device on the account, and creates one child
device per fan. There is **no need to add a device manually** — a hand-added device has
no parent and no device network ID, so it cannot work. To force a re-scan, open the app
and press **Done** again.

### Hubitat Package Manager

`packageManifest.json` is in HPM format. Add this repository URL as a custom source:

```
https://raw.githubusercontent.com/jakubsuchy/ac-infinity-hubitat/main/packageManifest.json
```

## What you get

| Capability | Attribute | Source field |
|---|---|---|
| `Switch` | `switch` | `powerState` |
| `SwitchLevel` | `level` (0–100%) | `onSpead` (1–10) × 10 |
| `TemperatureMeasurement` | `temperature` | `insideTemp` / 100 |
| custom | `speed` (0–10) | `onSpead` |
| custom | `mode` | `atType` |
| custom | `direction` (In / Out) | `toward` |
| custom | `toward` (0 / 1) | `toward` |
| custom | `outsideTemperature` | `outsideTemp` / 100 |
| custom | `statusText` | composed |

**Commands:** `on()`, `off()`, `refresh()`, `setSpeed(1-10)`, `setLevel(0-100)`,
`setDirection("In"|"Out")`, `setDirectionIn()`, `setDirectionOut()`,
`setMode("Manual"|"Temp Target"|"Timer"|"AI Differential")`.

### Level vs speed — why there are two

`SwitchLevel` is a **capability-defined 0–100 scale**, and Hubitat renders its command
as `Level to set (0 to 100)`. A driver cannot relabel it. So:

- `setLevel(n)` / dashboard sliders — 0–100%, where `10%` → speed 1, `100%` → speed 10.
  `setLevel(0)` switches the fan off.
- `setSpeed(n)` — the fan's native 1–10 scale, where `0` switches it off.

Use `setSpeed` when thinking in the device's own units; keep automations on `setLevel`
so sliders and other integrations behave normally. The `speed` attribute always reports
the raw device value, however it was set.

### Direction (In / Out)

`toward` is **binary on the device: `0` or `1`** — not `1`/`2`. Which value is
physically "In" depends on how the unit is installed, so the driver has a
**Swap In/Out labels** preference. `setDirectionIn()` / `setDirectionOut()` avoid
ambiguity entirely.

## Architecture

A parent app plus a child driver per fan — not a standalone driver.

| | Parent app | Child driver |
|---|---|---|
| Login, token, re-login | ✅ | — |
| Poll loop | ✅ | — |
| Discovery → child devices | ✅ | — |
| All HTTP | ✅ | — |
| Capabilities, attributes | — | ✅ |
| `on`/`off`/`setLevel`/… | — | ✅ (delegates to parent) |

The AC Infinity cloud is account-scoped: one login yields one token used for every
device, and `devInfoListAll` returns the whole account in one call. Credentials must
live in one place, and polling must happen once and fan out — otherwise N fans means
N tokens and N sessions against a host that is known to be flaky.

## API contract notes

Established by packet capture and verified against a live unit. None of this is
documented by AC Infinity, and it is the part most likely to break.

**`atType` is not the UIS enum.** For room-to-room fans:
`0=Off, 1=Manual, 2=Temp Target, 3=Timer, 4=AI Differential`.
On a Controller 69, `1` means *off*; here `1` means *running*. Never share the enum.

**`modeAndSettingIdStr` is keyed by the action, not the mode:**

| Action | idStr |
|---|---|
| any request that changes `powerState` | `[22]` (regardless of mode) |
| changing `toward` on its own | `[17]` |
| adjusting speed while already in Manual | `[18]` |
| entering Manual | `[16]` |
| entering Temp Target | `[16,19]` |
| entering Timer | `[16,21]` |
| entering AI Differential | `[16,20]` |

**The write must include 10 extra fields or the API rejects it with a bare `999999`:**
`deviceColor, hOsc, vOsc, insidePort, outsidePort, insideType, outsideType,
isAdvTempTrigger, lkType, standardMode`.

**And must omit 5 others**, or it is likewise rejected: `portParamData, secFucParams,
sensorSettingStr, sensorTransBuffStr, subDeviceVersion`.

Other quirks handled here:

- Success/failure is in the **body** (`code`), never the HTTP status. `200` means
  success; `999999` ("Operation failed") and `100001` are failures returned on an HTTP
  200 response.
- Endpoint paths are **case-sensitive**: `getdevModeSettingList` is all lowercase after
  `/dev/`. Wrong casing returns a 404, not an error message.
- The login form field is `appPasswordl` — trailing **L**, a vendor typo.
- Passwords are truncated to 25 characters, mirroring the mobile app.
- The `token` header is the `appId` returned by login; `userId` carries the same value.
- Writes are a `PUT` with every field in the query string (~3 KB). The payload is always
  rebuilt from a fresh read, because the API is read-modify-write.
- `outsideTemp == -32768` is an int16 "no sensor attached" sentinel and is filtered —
  otherwise it surfaces as −327.68 °C.

## Platform compatibility notes

Guardrails found against a live hub. Each is a hard compile or runtime failure:

- **No modifiers on script-level declarations.** `private static final String X = ...`
  is rejected; use `@Field final` with `import groovy.transform.Field`.
- **2-argument `schedule` only.** `schedule(name, cron, handler)` throws
  `MissingMethodException`; use `schedule(cron, handler)`.
- **No `return <expr>` in a `void` method** — the compiler rejects it outright.
- **Async HTTP callback shape varies by build.** `httpPost(params, "methodName")`,
  `asynchttpPost(params, "methodName")` and `httpPost(params) { resp -> }` are all seen
  in the wild and a build may have only one. The app negotiates this at runtime per
  verb and logs `HTTP POST transport negotiated: <shape>`; if none work it logs the real
  signatures it found via `HTTP diag ...`.
- **Command inputs need a parameter list.** `command "setSpeed"` renders a bare button
  that passes `null`; `command "setSpeed", [[name:"speed", type:"NUMBER"]]` renders a field.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `Login failed: ... (code ...)` | Wrong password, or the 25-character truncation. |
| Child device never appears | Saving code doesn't run it — the app must be installed via **Add User App**. If it logs `Driver not found`, the app's `addChildDevice` namespace/name must match the driver's `definition`. |
| `Write ... rejected (code 999999)` | One of the 10 required extra fields is missing, or one of the 5 unsent fields crept back in. |
| `Write ... rejected (code 100001)` | Wrong endpoint — this device needs `modeAndSetting`, not `addDevMode`. |
| 404 in logs | Endpoint casing. |
| `unrecognised atType N` | Device is reporting a mode this driver doesn't know; check debug logging. |
| Fan says success but doesn't move | The API can accept a write the device ignores — check `powerState`/`curMode` in a fresh poll. |

Enable debug logging in both app and driver to see the exact payload and routing
decision for each write.

## Limits

- **Polling**, not push — the API has no subscriptions. 1 minute is the practical floor.
- **One device family** (devType 33).
- **No humidity** — `deviceInfo.humidity` reads `0` on the tested unit, so it is omitted
  rather than publishing a fake value.
- **`power`** (reports ~750 while running) is undocumented and unused; only `onSpead` is
  trusted for speed.
- Not yet handled: timers/schedules (`schedStartTime`, `acitveTimerOff`, `onMinTime`,
  `onMaxTime`), temperature setpoints for Temp Target mode, and display settings
  (`backlightSwitch`, `keytoneSwitch`, which use a different small payload with
  idStr `[32,33,37]`).

## Acknowledgements

This project is an independent Groovy implementation for Hubitat — not a port — but
essentially every protocol fact above was learned from other people's reverse
engineering. Credit where it is due:

- **[dalinicus/homeassistant-acinfinity](https://github.com/dalinicus/homeassistant-acinfinity)**
  (@dalinicus) — the Home Assistant integration this work started from. Its client,
  constants, and `.bruno` API collection are the source for the endpoints, authentication
  flow, field names, and most of the quirks listed above (`appPasswordl`, the 25-character
  truncation, case-sensitive paths, `minversion: 3.5`).
- **[PR #155 — "Add support for room-to-room/through-wall fans (AC-TWT6, devType 33)"](https://github.com/dalinicus/homeassistant-acinfinity/pull/155)**
  by **[@tmeuze](https://github.com/tmeuze)** — sensors and metadata for `devType 33`,
  including the `insideTemp`/`outsideTemp` model and the `-32768` sentinel.
- **[PR #169 — "Add support: Room-to-Room Fan (AC-TWT6) Controls"](https://github.com/dalinicus/homeassistant-acinfinity/pull/169)**
  by **[@tmeuze](https://github.com/tmeuze)** — the room-to-room fan control protocol,
  established by packet capture of the official app. The `RoomToRoomFanMode` enum, the
  `modeAndSettingIdStr` table, `RoomToRoomFanExtraKeys`, the unsent-keys list, and the
  action-keyed idStr routing all come directly from that work.
- The `toward`, `atType` and `onSpead` field semantics were cross-checked against
  [prohand/gladys-acinfinity](https://github.com/prohand/gladys-acinfinity) and
  [keithah/homebridge-acinfinity](https://github.com/keithah/homebridge-acinfinity),
  which document the same cloud API.

AC Infinity, UIS, and AC-TWT6 are trademarks of AC Infinity Inc. This project is
unaffiliated with and not endorsed by AC Infinity. It talks to their undocumented cloud
API, which may change without notice and break this integration.

## License

Not yet declared. The upstream project ships an MIT `LICENSE` file, so MIT would be the
natural choice — add a `LICENSE` file before publishing if you want it to be explicit.
