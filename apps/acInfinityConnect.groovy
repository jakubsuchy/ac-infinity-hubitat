/**
 *  AC Infinity Connect
 *  Cloud connection for AC Infinity room-to-room / through-wall fans (devType 33,
 *  e.g. AC-TWT6). Owns the account credentials, the API token, the poll loop,
 *  device discovery and all HTTP. Creates one child device per fan.
 *
 *  Scope note: only devType 33 is claimed at present. UIS tent controllers
 *  (devType 11/18/20/21/22) use a different atType enum and different
 *  modeAndSettingIdStr manifests and are deliberately NOT handled here.
 *
 *  Licensed under the MIT License. See LICENSE.
 *  The AC Infinity cloud protocol details used here were reverse engineered - see
 *  the acknowledgements in README.md.
 */

import groovy.json.JsonSlurper
import java.net.URLEncoder
import groovy.transform.Field

definition(
    name: "AC Infinity Connect",
    namespace: "jsuchy",
    author: "Jimmy Suchy",
    description: "Cloud connection for AC Infinity room-to-room fans (devType 33 / AC-TWT6)",
    category: "Convenience",
    iconUrl: "",
    iconX2Url: "",
    singleInstance: true,
    importUrl: "https://raw.githubusercontent.com/jakubsuchy/ac-infinity-hubitat/main/apps/acInfinityConnect.groovy"
)

preferences {
    page(name: "configPage")
}

// ===========================================================================
// constants
// ===========================================================================

@Field final String API_BASE = "https://www.acinfinityserver.com"
@Field final String EP_LOGIN = "/api/user/appUserLogin"
@Field final String EP_DEVICE_LIST = "/api/user/devInfoListAll"
@Field final String EP_MODE_SETTINGS = "/api/dev/getdevModeSettingList"   // lowercase after /dev/ -- case sensitive
@Field final String EP_MODE_AND_SETTING = "/api/dev/modeAndSetting"
@Field final String USER_AGENT = "okhttp/4.12.0"

@Field final int ROOM_TO_ROOM_FAN_DEV_TYPE = 33
@Field final int NO_SENSOR_SENTINEL = -32768

/**
 * atType values for room-to-room fans. These do NOT match the UIS tent
 * controller enum: here 1 = Manual (running) and 0 = Off.
 */
@Field final Map MODE_LABELS = [
    "0": "Off",
    "1": "Manual",
    "2": "Temp Target",
    "3": "Timer",
    "4": "AI Differential"
]

/**
 * modeAndSettingIdStr is keyed by the ACTION being performed, not simply by the
 * current mode. Confirmed behaviour:
 *   - any request that changes powerState uses [22], whatever the mode is
 *   - changing which room air moves toward, on its own, uses [17]
 *   - adjusting fan speed while already in Manual uses [18], not Manual's [16]
 *   - entering a mode uses that mode's entry value
 */
@Field final String ID_STR_POWER = "[22]"
@Field final String ID_STR_DIRECTION = "[17]"
@Field final String ID_STR_MANUAL_STEADY = "[18]"
@Field final Map ID_STR_BY_MODE = [
    "0": "[22]",      // off: best-effort, lets non-mode writes succeed while powered off
    "1": "[16]",      // entering Manual
    "2": "[16,19]",   // entering Temp Target
    "3": "[16,21]",   // entering Timer
    "4": "[16,20]"    // entering AI Differential
]

/**
 * Fields this device's firmware requires in a modeAndSetting write that are not
 * part of the general controller key set. Omitting any of them makes the API
 * reject the whole request with a bare code 999999 "Operation failed".
 */
@Field final List ROOM_TO_ROOM_FAN_EXTRA_KEYS = [
    "deviceColor", "hOsc", "vOsc", "insidePort", "outsidePort",
    "insideType", "outsideType", "isAdvTempTrigger", "lkType", "standardMode"
]

/**
 * Fields the official app never sends to this device; sending them causes the
 * write to be rejected.
 */
@Field final List ROOM_TO_ROOM_FAN_UNSENT_KEYS = [
    "portParamData", "secFucParams", "sensorSettingStr",
    "sensorTransBuffStr", "subDeviceVersion"
]

/** Canonical modeAndSetting field set for this controller family. */
@Field final List MODE_SETTING_KEYS = ("""
devId, port, externalPort, modeType, masterPort, modeAndSettingIdStr, subDeviceId, subDeviceType
subDeviceVersion, devCompany, loadType, powerState, power, loadState, speak, abnormalState, toward
onSpead, offSpead, onSelfSpead, atType, surplus, schedStartTime, schedEndtTime, acitveTimerOn, acitveTimerOff
activeCycleOn, activeCycleOff, activeHtVpd, activeHtVpdNums, activeLtVpd, activeLtVpdNums, vpdstatus
vpdnums, vpdSettingMode, targetVpd, targetVpdSwitch, isUpdateVpdNums, devHt, activeHt, devLt, activeLt
temperature, targetTemp, targetTSwitch, insideTemp, outsideTemp, devHtf, devLtf, temperatureF, targetTempF
devHh, activeHh, devLh, activeLh, humidity, targetHumi, targetHumiSwitch, trend, tTrend, hTrend, insideTrend
outsideTrend, unit, ecOrTds, ecUnit, tdsUnit, ecTdsSettingMode, ecTdsAccuracy, ecTdsTargetSwitch
ecTdsTargetValueEcUs, ecTdsTargetValueEcMs, ecTdsTargetValueTdsPpm, ecTdsTargetValueTdsPpt, ecTdsHighSwitch
ecTdsHighValueEcUs, ecTdsHighValueEcMs, ecTdsHighValueTdsPpm, ecTdsHighValueTdsPpt, ecTdsLowSwitchEc
ecTdsLowSwitchTds, ecTdsLowValueEcUs, ecTdsLowValueEcMs, ecTdsLowValueTdsPpm, ecTdsLowValueTdsPpt
phSettingMode, phAccuracy, phTargetSwitch, phTargetValue, phHighSwitch, phHighValue, phLowSwitch
phLowValue, co2SettingMode, co2Accuracy, co2TargetSwitch, co2TargetValue, co2HighSwitch, co2HighValue
co2LowSwitch, co2LowValue, co2FanSettingMode, co2FanAccuracy, co2FanTargetSwitch, co2FanTargetValue
co2FanHighSwitch, co2FanHighValue, co2FanLowSwitch, co2FanLowValue, moistureSettingMode, moistureAccuracy
moistureTargetSwitch, moistureTargetValue, moistureHighSwitch, moistureHighValue, moistureLowSwitch
moistureLowValue, waterLevelSettingMode, waterLevelAccuracy, waterLevelTargetSwitch, waterLevelTargetValue
waterLevelHighSwitch, waterLevelHighValue, waterLevelLowSwitch, waterLevelLowValue, waterTempSettingMode
waterTempAccuracy, waterTempTargetSwitch, waterTempTargetValue, waterTempHighSwitch, waterTempHighValue
waterTempLowSwitch, waterTempLowValue, waterTempTargetValueF, waterTempHighValueF, waterTempLowValueF
isOpenAutomation, settingMode, onlyUpdateSpeed, restore, onTimeSwitch, onTime, onMinTime, onMaxTime
isOnMinMaxTime, offDoseTime, onDoseTime, isOpenDoseTime, photocellSwitch, keytoneSwitch, hasKeytoneSwitch
backlightSwitch, hasBacklightSwitch, devLight, sensorOneType, sensorTwoType, zoneSensorType, sensorSettingStr
sensorTransBuffStr, portParamData, otaUpdating, supportOta, secFucStatus, secFucDevtype, secFucDevEffect
secFucParamNums, secFucParams
""").split(/[\s,]+/).findAll { it }

/** Quartz cron for each selectable poll interval. */
@Field final Map POLL_CRONS = [
    "1 minute": "0 0/1 * * * ?",
    "2 minutes": "0 0/2 * * * ?",
    "5 minutes": "0 0/5 * * * ?",
    "15 minutes": "0 0/15 * * * ?"
]

// ===========================================================================
// preferences UI
// ===========================================================================

def configPage() {
    dynamicPage(name: "configPage", title: "AC Infinity Connect", install: true, uninstall: true) {
        section("AC Infinity account") {
            input "email", "text", title: "Email", required: true
            input "password", "password", title: "Password", required: true
            input "pollInterval", "enum", title: "Poll interval",
                options: POLL_CRONS.keySet().toList(), defaultValue: "1 minute", required: true
        }
        section("Logging") {
            input "logEnable", "bool", title: "Enable debug logging", defaultValue: false
        }
        section("Status") {
            if (state.lastPoll) {
                paragraph "Last successful poll: ${state.lastPoll}"
            }
            if (state.lastError) {
                paragraph "Last error: ${state.lastError}"
            }
            paragraph "Fans are created automatically when the app is installed or its " +
                "preferences are saved. Saving preferences also forces a fresh login."
        }
    }
}

// ===========================================================================
// lifecycle
// ===========================================================================

def installed() {
    logInfo "installed"
    initialize()
}

def updated() {
    logInfo "preferences updated - re-authenticating"
    unschedule()
    initialize()
}

def uninstalled() {
    unschedule()
}

private void initialize() {
    unschedule()
    String cron = POLL_CRONS[pollInterval] ?: POLL_CRONS["1 minute"]
    schedule(cron, "poll")
    state.token = null          // force a fresh login
    state.lastError = null
    state.httpTransportPost = null   // re-negotiate for this run
    state.httpTransportPut = null
    logHttpDiagnostics()
    poll()
}

// ===========================================================================
// polling
// ===========================================================================

def poll() {
    if (!email || !password) {
        fail "Account email and password are required"
        return
    }
    if (!state.token) {
        login()
        return
    }
    fetchDeviceList()
}

private void login() {
    Map body = [appEmail: email, appPasswordl: truncatePassword(password)]
    postForm(EP_LOGIN, body, "handleLogin")
}

/** The AC Infinity API rejects passwords longer than 25 characters; the mobile app truncates. */
private String truncatePassword(String raw) {
    return (raw && raw.length() > 25) ? raw.substring(0, 25) : raw
}

def handleLogin(response, data) {
    Map json = asMap(response)
    if (json == null) {
        fail "Login: no response from AC Infinity"
        return
    }
    if (toInt(json.code) != 200) {
        fail "Login failed: ${json.msg ?: 'unknown error'} (code ${json.code})"
        return
    }

    String appId = json.data?.appId
    if (!appId) {
        fail "Login succeeded but no appId was returned"
        return
    }

    state.token = appId
    logInfo "authenticated"

    // A command arrived while we had no token - run it now, it will re-read settings first.
    Map pending = state.pendingWrite
    if (pending) {
        state.pendingWrite = null
        applyWrite(pending.devId.toString(), (Map) pending.keyValues, pending.kind?.toString())
        return
    }

    fetchDeviceList()
}

private void fetchDeviceList() {
    postForm(EP_DEVICE_LIST, [userId: state.token], "handleDeviceList")
}

def handleDeviceList(response, data) {
    Map json = asMap(response)
    if (json == null) {
        fail "Device list: no response from AC Infinity"
        return
    }
    if (toInt(json.code) != 200) {
        fail "Device list failed: ${json.msg ?: 'unknown error'} (code ${json.code})"
        return
    }

    List fans = (json.data ?: []).findAll { toInt(it.devType) == ROOM_TO_ROOM_FAN_DEV_TYPE }

    // Keep only what we publish. The raw device object is ~190 fields and app
    // state has a size ceiling, so storing it verbatim would not scale past a
    // couple of fans.
    Map devices = [:]
    fans.each { fan ->
        Map info = (fan.deviceInfo instanceof Map) ? (Map) fan.deviceInfo : [:]
        devices[fan.devId.toString()] = [
            devId: fan.devId.toString(),
            devName: fan.devName,
            devCode: fan.devCode,
            online: info.online != null ? info.online : fan.online,
            powerState: info.powerState,
            power: info.power,
            curMode: info.curMode,
            toward: info.toward,
            insideTemp: info.insideTemp,
            outsideTemp: info.outsideTemp,
            unit: info.unit,
            lastDataTime: info.lastDataTime
        ]
    }
    state.devices = devices

    syncChildDevices(fans)
    state.lastPoll = new Date().format("yyyy-MM-dd HH:mm:ss")
    state.lastError = null

    logDebug "found ${fans.size()} room-to-room fan(s)"
    fans.each { fetchModeSettings(it.devId.toString()) }
}

private void fetchModeSettings(String devId) {
    if (!state.token) {
        login()
        return
    }
    postForm(EP_MODE_SETTINGS, [devId: devId, port: 0], "handleModeSettings", [devId: devId])
}

def handleModeSettings(response, data) {
    Map json = asMap(response)
    String devId = data?.devId?.toString()

    if (json == null || toInt(json.code) != 200) {
        fail "Mode settings for ${devId}: ${json?.msg ?: 'no response'}"
        return
    }

    Map raw = (Map) json.data ?: [:]
    Map flat = [:]
    if (raw.devSetting instanceof Map) {
        flat.putAll(raw.devSetting)
    }
    flat.putAll(raw)
    flat.remove("devSetting")

    if (!state.settings) {
        state.settings = [:]
    }
    state.settings[devId] = flat

    // A write was waiting on fresh settings: build it from what the device just
    // reported, so a change made in the mobile app is not clobbered.
    Map pending = state.pendingWrite
    if (pending && pending.devId?.toString() == devId) {
        state.pendingWrite = null

        Map keyValues = new LinkedHashMap((Map) pending.keyValues)
        String kind = pending.kind?.toString()

        // Asking for a speed while powered off should switch the fan on; the
        // payload builder routes this via the power-action idStr.
        if (kind == "speed" && toInt(flat.get("atType")) == 0 && !keyValues.containsKey("powerState")) {
            keyValues.powerState = 1
        }

        Map payload = buildPayload(devId, flat, keyValues, kind)
        if (payload != null) {
            putModeAndSetting(devId, payload)
        }
        return
    }

    publishDevice(devId)
}

/** Force a refresh of one device, called from the child driver's refresh(). */
def refreshDevice(String devId) {
    fetchModeSettings(devId.toString())
}

// ===========================================================================
// commands from child devices
// ===========================================================================

def setPower(String devId, boolean on) {
    applyWrite(devId.toString(), [powerState: on ? 1 : 0], "power")
}

def setFanSpeed(String devId, int speed) {
    int clamped = Math.max(1, Math.min(10, speed))
    applyWrite(devId.toString(), [onSpead: clamped], "speed")
}

/**
 * Airflow direction. The device field is binary: toward = 1 or 0. Which one is
 * "In" is resolved in the driver, which owns the swap preference.
 */
def setToward(String devId, int toward) {
    int value = (toward == 1) ? 1 : 0
    applyWrite(devId.toString(), [toward: value], "direction")
}

def setMode(String devId, String mode) {
    String wanted = mode?.trim()?.toLowerCase()
    String key = MODE_LABELS.find { it.value.toLowerCase() == wanted }?.key
    if (key == null) {
        fail "Unknown mode '${mode}'. Valid: ${MODE_LABELS.values().join(', ')}"
        return
    }
    applyWrite(devId.toString(), [atType: toInt(key)], "mode")
}

// ===========================================================================
// write path
// ===========================================================================

/**
 * Queue a write and pull fresh device settings first. The API is
 * read-modify-write, so the payload is always assembled from current device
 * state rather than a cached copy.
 */
private void applyWrite(String devId, Map keyValues, String kind) {
    if (!state.token) {
        state.pendingWrite = [devId: devId, keyValues: keyValues, kind: kind]
        login()
        return
    }

    state.pendingWrite = [devId: devId, keyValues: keyValues, kind: kind]
    fetchModeSettings(devId)
}

/**
 * Assemble a modeAndSetting payload: start from the canonical key set, take the
 * caller's values, fall back to what the device currently reports, then 0.
 * Routing the idStr is the subtle part - see the ID_STR_* docs above.
 */
private Map buildPayload(String devId, Map flat, Map keyValues, String kind) {
    int previousAtType = toInt(flat.get("atType"))

    Map payload = [:]
    (MODE_SETTING_KEYS + ROOM_TO_ROOM_FAN_EXTRA_KEYS).each { String key ->
        if (key == "modeAndSettingIdStr") {
            return
        }
        def value
        if (keyValues.containsKey(key)) {
            value = keyValues[key]
        } else if (flat.containsKey(key)) {
            value = flat[key]
        } else {
            value = 0
        }
        payload[key] = (value == null) ? 0 : value
    }

    // These are rejected by this device's firmware.
    ROOM_TO_ROOM_FAN_UNSENT_KEYS.each { payload.remove(it) }

    payload.devId = devId
    payload.port = 0
    payload.externalPort = 0

    int atType = toInt(payload.atType)
    if (!ID_STR_BY_MODE.containsKey(atType.toString())) {
        fail "Cannot write to ${devId}: unrecognised atType ${atType}"
        return null
    }

    Set changed = keyValues.keySet()
    if (changed.contains("powerState")) {
        payload.modeAndSettingIdStr = ID_STR_POWER
    } else if (changed == (["toward"] as Set)) {
        payload.modeAndSettingIdStr = ID_STR_DIRECTION
    } else if (changed == (["onSpead"] as Set) && atType == previousAtType) {
        payload.modeAndSettingIdStr = ID_STR_MANUAL_STEADY
    } else if (atType == 1 && atType == previousAtType) {
        // Already in Manual and only adjusting a value within it.
        payload.modeAndSettingIdStr = ID_STR_MANUAL_STEADY
    } else {
        payload.modeAndSettingIdStr = ID_STR_BY_MODE[atType.toString()]
    }

    logDebug "write ${kind} devId=${devId} atType ${previousAtType}->${atType} " +
        "idStr=${payload.modeAndSettingIdStr} changed=${changed}"
    return payload
}

private void putModeAndSetting(String devId, Map payload) {
    // The API takes this as a PUT with every field in the query string (~3 KB).
    String url = API_BASE + EP_MODE_AND_SETTING + "?" + encodeQuery(payload)
    Map params = [
        uri: url,
        headers: [
            "User-Agent": USER_AGENT,
            "token": state.token,
            "minversion": "3.5"     // required for modeAndSetting
        ],
        timeout: 30,
        data: [devId: devId]
    ]
    doPut(params, "handleWrite", [devId: devId])
}

def handleWrite(response, data) {
    String devId = data?.devId?.toString()
    Map json = asMap(response)

    if (json == null) {
        fail "Write to ${devId}: no response from AC Infinity"
        return
    }

    // Success is carried in the body, not the HTTP status.
    int code = toInt(json.code)
    if (code != 200) {
        fail "Write to ${devId} rejected: ${json.msg ?: 'unknown'} (code ${code})"
        return
    }

    logInfo "write to ${devId} accepted; re-reading state"
    fetchModeSettings(devId)
    fetchDeviceList()
}

// ===========================================================================
// child devices / events
// ===========================================================================

private void syncChildDevices(List fans) {
    List<String> liveIds = []

    fans.each { fan ->
        String devId = fan.devId.toString()
        liveIds << devId

        if (!getChildDevice(devId)) {
            String label = fan.devName
            if (!label || label == "New Device") {
                label = "AC Infinity Fan (${fan.devCode ?: devId})"
            }
            try {
                addChildDevice(
                    "jsuchy",
                    "AC Infinity Room-to-Room Fan",
                    devId,
                    [name: label, label: label, isComponent: false]
                )
                logInfo "created child device '${label}' (${devId})"
            } catch (Exception e) {
                log.error "Failed to create child device ${devId}: ${e}"
            }
        }
    }

    // Drop children for fans that no longer exist on the account.
    getChildDevices()?.each { child ->
        if (!liveIds.contains(child.deviceNetworkId)) {
            logInfo "removing child device ${child.deviceNetworkId} - no longer on account"
            try {
                deleteChildDevice(child.deviceNetworkId)
            } catch (Exception e) {
                log.error "Failed to delete child device ${child.deviceNetworkId}: ${e}"
            }
        }
    }
}

private void publishDevice(String devId) {
    def child = getChildDevice(devId)
    Map info = (Map) state.devices?.get(devId)
    Map settings = (Map) state.settings?.get(devId)

    if (!child || !info) {
        return
    }
    settings = settings ?: [:]

    List events = []

    boolean powered = toInt(info.powerState) == 1
    events << [name: "switch", value: powered ? "on" : "off"]

    int atType = toInt(settings.atType)
    events << [name: "mode", value: MODE_LABELS[atType.toString()] ?: "Unknown (${atType})"]

    // Level is only meaningful while running; report 0 when off.
    int nativeSpeed = toInt(settings.onSpead)
    int level = powered ? Math.max(0, Math.min(100, nativeSpeed * 10)) : 0
    events << [name: "level", value: level]
    events << [name: "speed", value: powered ? nativeSpeed : 0]

    // Binary on the device (0/1). The driver turns this into In/Out.
    int toward = toInt(settings.toward, toInt(info.toward, 1))
    events << [name: "toward", value: toward]

    Double inside = scaleHundredths(info.insideTemp)
    if (inside != null) {
        events << [name: "temperature", value: inside, unit: "C"]
    }

    Double outside = scaleHundredths(info.outsideTemp)
    if (outside != null) {
        events << [name: "outsideTemperature", value: outside]
    }

    events << [name: "statusText", value: buildStatusText(info, settings, powered)]

    child.parse(events)
    logDebug "published ${devId}: ${events.collect { it.name + '=' + it.value }.join(', ')}"
}

private String buildStatusText(Map info, Map settings, boolean powered) {
    if (!powered) {
        return "Off"
    }
    StringBuilder sb = new StringBuilder()
    sb.append(MODE_LABELS[toInt(settings.atType).toString()] ?: "Running")
    int speed = toInt(settings.onSpead)
    if (speed > 0) {
        sb.append(" at ").append(speed).append("/10")
    }
    Double inside = scaleHundredths(info.insideTemp)
    if (inside != null) {
        sb.append(" (inside ").append(inside).append(" C)")
    }
    return sb.toString()
}

/**
 * Device temperatures are hundredths of a degree; -32768 means "no sensor
 * attached" and must not be shown as -327.68.
 */
private Double scaleHundredths(raw) {
    if (raw == null) {
        return null
    }
    int value = toInt(raw)
    if (value == NO_SENSOR_SENTINEL) {
        return null
    }
    return value / 100.0d
}

// ===========================================================================
// HTTP helpers
// ===========================================================================

private void postForm(String path, Map body, String callback, Map context = [:]) {
    Map headers = ["User-Agent": USER_AGENT]
    if (state.token) {
        headers["token"] = state.token
    }

    Map params = [
        uri: API_BASE + path,
        headers: headers,
        requestContentType: "application/x-www-form-urlencoded",
        body: body,
        timeout: 30
    ]
    if (context) {
        params.data = context
    }

    doPost(params, callback, context)
}

// ---------------------------------------------------------------------------
// HTTP transport negotiation
//
// Hubitat platform builds differ in how an async HTTP callback is supplied:
//   httpPost(params, "methodName")      some builds
//   asynchttpPost(params, "methodName") SmartThings-compatible alias
//   httpPost(params) { response -> }    closure form
// Only the first shape that actually exists will send a request, so trying
// them in order is safe - the others throw MissingMethodException before any
// network activity happens.
// ---------------------------------------------------------------------------

private void doPost(Map params, String callback, Map context) {
    if (state.httpTransportPost != null) {
        sendVia(state.httpTransportPost, params, callback, context, false)
        return
    }

    for (String shape : ["byName", "asyncAlias", "closure"]) {
        try {
            sendVia(shape, params, callback, context, false)
            state.httpTransportPost = shape
            logInfo "HTTP POST transport negotiated: ${shape}"
            return
        } catch (MissingMethodException ignored) {
            logDebug "POST transport '${shape}' not available"
        }
    }

    fail "No usable async HTTP POST method on this platform"
    logHttpDiagnostics()
}

private void doPut(Map params, String callback, Map context) {
    if (state.httpTransportPut != null) {
        sendVia(state.httpTransportPut, params, callback, context, true)
        return
    }

    for (String shape : ["byName", "asyncAlias", "closure"]) {
        try {
            sendVia(shape, params, callback, context, true)
            state.httpTransportPut = shape
            logInfo "HTTP PUT transport negotiated: ${shape}"
            return
        } catch (MissingMethodException ignored) {
            logDebug "PUT transport '${shape}' not available"
        }
    }

    fail "No usable async HTTP PUT method on this platform"
    logHttpDiagnostics()
}

private void sendVia(String shape, Map params, String callback, Map context, boolean isPut = false) {
    switch (shape) {
        case "byName":
            if (isPut) {
                httpPut(params, callback)
            } else {
                httpPost(params, callback)
            }
            return
        case "asyncAlias":
            if (isPut) {
                asynchttpPut(params, callback)
            } else {
                asynchttpPost(params, callback)
            }
            return
        case "closure":
            if (isPut) {
                httpPut(params) { response -> dispatch(callback, response, context) }
            } else {
                httpPost(params) { response -> dispatch(callback, response, context) }
            }
            return
        default:
            throw new MissingMethodException(isPut ? "httpPut" : "httpPost", this.class, [params, callback] as Object[])
    }
}

/** Route a closure-style callback back to the named handler. */
private void dispatch(String callback, def response, Map context) {
    switch (callback) {
        case "handleLogin":
            handleLogin(response, context)
            break
        case "handleDeviceList":
            handleDeviceList(response, context)
            break
        case "handleModeSettings":
            handleModeSettings(response, context)
            break
        case "handleWrite":
            handleWrite(response, context)
            break
        default:
            log.warn "Unknown async callback '${callback}'"
    }
}

/** Report what HTTP methods this platform actually exposes, for diagnosis. */
private void logHttpDiagnostics() {
    List names = ["httpPost", "httpPut", "httpGet", "asynchttpPost", "asynchttpPut", "asynchttpGet"]
    names.each { String name ->
        String detail
        try {
            def signatures = this.metaClass.respondsTo(this, name)
            if (signatures) {
                detail = signatures.collect { method ->
                    method.nativeParameterTypes.collect { it.simpleName }.join(",")
                }.join(" | ")
            } else {
                detail = "NONE"
            }
        } catch (Throwable t) {
            detail = "probe failed: ${t.class.simpleName}"
        }
        log.warn "HTTP diag ${name}: ${detail}"
    }
}

/** URL-encode a map into a query string, preserving the order given. */
private String encodeQuery(Map values) {
    return values.collect { key, value ->
        String k = URLEncoder.encode(key.toString(), "UTF-8")
        String v = URLEncoder.encode(value == null ? "" : value.toString(), "UTF-8")
        "${k}=${v}"
    }.join("&")
}

/**
 * Hubitat hands back either a parsed object or a raw body depending on the
 * content type. Normalise to a Map, and never assume the HTTP status tells the
 * whole story - this API reports failure inside the body.
 */
private Map asMap(response) {
    if (response == null) {
        return null
    }
    def body = response.data
    if (body instanceof Map) {
        return (Map) body
    }
    if (body == null || body.toString().trim() == "") {
        return null
    }
    try {
        def parsed = new JsonSlurper().parseText(body.toString())
        return (parsed instanceof Map) ? (Map) parsed : null
    } catch (Exception e) {
        logDebug "could not parse response body as JSON: ${e}"
        return null
    }
}

private int toInt(value, int fallback = 0) {
    if (value == null) {
        return fallback
    }
    if (value instanceof Number) {
        return ((Number) value).intValue()
    }
    try {
        return Integer.parseInt(value.toString().trim())
    } catch (Exception e) {
        try {
            return Math.round(Double.parseDouble(value.toString().trim())) as int
        } catch (Exception ignored) {
            return fallback
        }
    }
}

private void fail(String message) {
    log.warn message
    state.lastError = message
}

private void logInfo(String message) {
    log.info message
}

private void logDebug(String message) {
    if (logEnable) {
        log.debug message
    }
}
