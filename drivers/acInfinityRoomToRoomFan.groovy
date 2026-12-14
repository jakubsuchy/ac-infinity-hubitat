/**
 *  AC Infinity Room-to-Room Fan
 *  Child device driver for AC Infinity room-to-room / through-wall fans (devType 33,
 *  e.g. AC-TWT6). All HTTP, authentication and polling live in the parent app
 *  "AC Infinity Connect" -- this driver only holds capabilities and translates
 *  commands into calls on the parent.
 *
 *  Licensed under the MIT License. See LICENSE.
 *  The AC Infinity cloud protocol details used here were reverse engineered - see
 *  the acknowledgements in README.md.
 */

metadata {
    definition(
        name: "AC Infinity Room-to-Room Fan",
        namespace: "jsuchy",
        author: "Jimmy Suchy",
        importUrl: "https://raw.githubusercontent.com/jakubsuchy/ac-infinity-hubitat/main/drivers/acInfinityRoomToRoomFan.groovy"
    ) {
        capability "Switch"                     // powerState
        capability "SwitchLevel"                // 0-100% (capability-defined), maps to speed 1-10
        capability "TemperatureMeasurement"     // inside room temperature
        capability "Sensor"
        capability "Refresh"

        // Accepts 1-10, or 0 to switch off. Exists because SwitchLevel's
        // "Level to set (0 to 100)" label is fixed by the capability and cannot
        // be relabelled - use this when you want the device's native 1-10 scale.
        command "setSpeed", [[name: "speed", type: "NUMBER",
                              description: "Fan speed 1-10 (0 = off)"]]

        // "In" or "Out" -- which way air is pushed through the wall.
        command "setDirection", [[name: "direction", type: "ENUM",
                                  constraints: ["In", "Out"],
                                  description: "Airflow direction"]]
        command "setDirectionIn"
        command "setDirectionOut"

        command "setMode", [[name: "mode", type: "ENUM",
                             constraints: ["Manual", "Temp Target", "Timer", "AI Differential"],
                             description: "Operating mode"]]

        attribute "mode", "string"              // Off / Manual / Temp Target / Timer / AI Differential
        attribute "speed", "number"             // native 0-10
        attribute "direction", "string"         // In / Out
        attribute "toward", "number"            // raw device field: 0 or 1
        attribute "outsideTemperature", "number"
        attribute "statusText", "string"
    }

    preferences {
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
        input name: "invertDirection", type: "bool", title: "Swap In/Out labels",
              description: "Tick this if In and Out read backwards for your installation.",
              defaultValue: false
    }
}

// ---------------------------------------------------------------------------
// lifecycle
// ---------------------------------------------------------------------------

def installed() {
    log.info "${device.displayName}: installed"
}

def updated() {
    log.info "${device.displayName}: preferences updated"
    // Re-publish the direction label in case the swap preference changed.
    if (state.toward != null) {
        sendEvent(name: "direction", value: directionLabel(state.toward))
    }
}

// ---------------------------------------------------------------------------
// commands -> parent app
// ---------------------------------------------------------------------------

def on() {
    logDebug "on()"
    parent?.setPower(device.deviceNetworkId, true)
}

def off() {
    logDebug "off()"
    parent?.setPower(device.deviceNetworkId, false)
}

def refresh() {
    logDebug "refresh()"
    parent?.refreshDevice(device.deviceNetworkId)
}

/**
 * SwitchLevel is 0-100 by capability definition, so 10% -> speed 1 and
 * 100% -> speed 10. Level 0 is off. Use setSpeed() for the native 1-10 scale.
 */
def setLevel(level) {
    setLevel(level, null)
}

def setLevel(level, rate) {
    int percent = Math.max(0, Math.min(100, toInt(level)))

    // Convention for a fan: level 0 is off, not "running at zero".
    if (percent == 0) {
        return off()
    }

    int speed = Math.max(1, Math.min(10, Math.round(percent / 10) as int))
    logDebug "setLevel(${percent}%) -> device speed ${speed}"
    parent?.setFanSpeed(device.deviceNetworkId, speed)
}

/** Native fan speed, 1-10. Speed 0 switches the fan off. */
def setSpeed(speed) {
    int value = toInt(speed)
    logDebug "setSpeed(${value})"
    if (value <= 0) {
        return off()
    }
    parent?.setFanSpeed(device.deviceNetworkId, Math.max(1, Math.min(10, value)))
}

/**
 * Airflow direction: "In" or "Out". The device field is binary (toward = 0 or 1);
 * which physical direction each value means depends on installation, so the
 * "Swap In/Out labels" preference flips it if it reads backwards.
 */
def setDirection(String direction) {
    String value = direction?.trim()?.toLowerCase()
    if (!value) {
        return
    }
    if (!(value.startsWith("in") || value.startsWith("out"))) {
        log.warn "${device.displayName}: setDirection expected 'In' or 'Out', got '${direction}'"
        return
    }

    int toward = value.startsWith("in") ? 1 : 0
    if (invertDirection) {
        toward = (toward == 1) ? 0 : 1
    }

    logDebug "setDirection(${direction}) -> toward=${toward}"
    parent?.setToward(device.deviceNetworkId, toward)
}

def setDirectionIn() {
    setDirection("In")
}

def setDirectionOut() {
    setDirection("Out")
}

/**
 * Operating mode by label. atType for this device family is NOT the UIS tent
 * controller enum: here 1 = Manual (running) and 0 = off.
 */
def setMode(String mode) {
    logDebug "setMode(${mode})"
    parent?.setMode(device.deviceNetworkId, mode)
}

// ---------------------------------------------------------------------------
// inbound events from the parent app
// ---------------------------------------------------------------------------

/**
 * The parent app calls child.parse([[name:..., value:...], ...]).
 * "toward" is intercepted so the In/Out label can be derived here, where the
 * swap preference lives.
 */
def parse(List events) {
    events?.each { Map event ->
        if (event?.name == "toward") {
            state.toward = event.value
            sendEvent(name: "toward", value: event.value)
            sendEvent(name: "direction", value: directionLabel(event.value))
        } else if (event?.name) {
            sendEvent(event)
        }
    }
}

private String directionLabel(towardValue) {
    int toward = toInt(towardValue)

    // toward == 1 is "In" unless the user has swapped the labels.
    boolean oneIsIn = !(invertDirection ?: false)
    boolean isIn = (toward == 1) == oneIsIn
    return isIn ? "In" : "Out"
}

private int toInt(value) {
    if (value == null) {
        return 0
    }
    if (value instanceof Number) {
        return ((Number) value).intValue()
    }
    try {
        return Integer.parseInt(value.toString().trim())
    } catch (Exception ignored) {
        try {
            return Math.round(Double.parseDouble(value.toString().trim())) as int
        } catch (Exception ignored2) {
            return 0
        }
    }
}

private void logDebug(String message) {
    if (logEnable) {
        log.debug message
    }
}
