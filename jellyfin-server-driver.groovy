/*
 * Jellyfin Server (parent driver)
 *
 * - WebSocket push (Sessions / LibraryChanged / ServerRestarting ...), polling as fallback
 * - Creates one "Jellyfin Client" child per Jellyfin client (device) automatically
 * - Parent attributes mirror the most recently active client
 * - Server info, library refresh / restart / shutdown, latest 5 added items with audio + subtitle languages
 */
import groovy.json.JsonSlurper
import groovy.json.JsonOutput

metadata {
    definition(name: "Jellyfin Server", namespace: "ice", author: "Ice") {
        capability "Initialize"
        capability "Refresh"
        capability "MediaTransport"
        capability "AudioVolume"

        // server
        attribute "serverStatus", "string"
        attribute "serverName", "string"
        attribute "serverVersion", "string"
        attribute "localAddress", "string"
        attribute "operatingSystem", "string"
        attribute "hasPendingRestart", "string"
        attribute "updateAvailable", "string"
        attribute "webSocket", "string"
        attribute "activeStreams", "number"

        // now playing (mirrors the most recently active client)
        attribute "activeDevice", "string"
        attribute "userName", "string"
        attribute "mediaType", "string"
        attribute "title", "string"
        attribute "displayTitle", "string"
        attribute "seriesName", "string"
        attribute "season", "number"
        attribute "episode", "number"
        attribute "artist", "string"
        attribute "album", "string"
        attribute "year", "number"
        attribute "position", "number"
        attribute "duration", "number"
        attribute "progress", "number"
        attribute "posterUrl", "string"
        attribute "posterHtml", "string"

        // library
        attribute "lastAddedItem", "string"
        attribute "lastAddedType", "string"
        attribute "latest1", "string"
        attribute "latest2", "string"
        attribute "latest3", "string"
        attribute "latest4", "string"
        attribute "latest5", "string"
        attribute "latestItemsHtml", "string"
        attribute "latestItemsJson", "string"

        command "reconnect"
        command "refreshLibrary"
        command "restartServer"
        command "shutdownServer"
        command "setConnection", [[name: "Host", type: "STRING"], [name: "Port", type: "STRING"],
                                  [name: "Use HTTPS (true/false)", type: "STRING"], [name: "API key", type: "STRING"]]
    }

    preferences {
        input name: "host", type: "text", title: "Server host / IP", required: true
        input name: "port", type: "number", title: "Port", defaultValue: 8096, required: true
        input name: "useSsl", type: "bool", title: "Use HTTPS", defaultValue: false
        input name: "apiKey", type: "password", title: "API key", required: true
        input name: "wsPushMs", type: "number", title: "WebSocket session push interval (ms)", defaultValue: 2000
        input name: "pollSeconds", type: "number", title: "Fallback polling interval (s, used only while WebSocket is down)", defaultValue: 10
        input name: "positionStepSec", type: "number", title: "Update position/progress attributes every N seconds (0 = only on state change)", defaultValue: 30
        input name: "childMode", type: "enum", title: "Child devices", defaultValue: "playback",
              options: [playback: "Create when a client first plays something", remote: "Create for every remote-controllable client", off: "Never create automatically"]
        input name: "ignoreClients", type: "text", title: "Ignore clients (comma separated; matches device or client name)", required: false
        input name: "latestTypes", type: "enum", title: "Item types for 'latest added'", multiple: true,
              options: ["Movie", "Episode", "Audio"], defaultValue: ["Movie", "Episode"]
        input name: "clearOnStop", type: "bool", title: "Clear title/poster/etc. when playback stops (otherwise last played info stays)", defaultValue: false
        input name: "appendApiKey", type: "bool", title: "Append API key to poster URLs (only if posters do not load without it)", defaultValue: false
        input name: "allowPower", type: "bool", title: "Allow restartServer / shutdownServer commands", defaultValue: false
        input name: "logEnable", type: "bool", title: "Enable debug logging (auto-off after 30 min)", defaultValue: true
    }
}

// ------------------------------------------------------------------ lifecycle

void installed() { log.info "Jellyfin Server driver installed" }

void updated() { initialize() }

void logsOff() { device.updateSetting("logEnable", [value: "false", type: "bool"]) }

void setConnection(String h, String p, String ssl, String key) {
    device.updateSetting("host", [type: "text", value: h])
    device.updateSetting("port", [type: "number", value: (p ?: "8096") as Integer])
    device.updateSetting("useSsl", [type: "bool", value: ssl == "true"])
    device.updateSetting("apiKey", [type: "password", value: key])
    runIn(1, "initialize")
}

void initialize() {
    unschedule()
    state.wsConnected = false
    state.fails = 0
    state.slowCounter = 0
    if (device.currentValue("transportStatus") == null) sendEvent(name: "transportStatus", value: "stopped")
    if (device.currentValue("webSocket") == null) sendEvent(name: "webSocket", value: "disconnected")
    if (!settings.host || !settings.apiKey) {
        log.warn "Set host and API key (or use the Jellyfin Connector app)"
        return
    }
    wsConnect()
    runIn(2, "fetchServerInfo")
    runIn(3, "fetchSessions")
    runIn(6, "fetchLatest")
    runIn(pollStep(), "pollTick")
    if (logEnable) runIn(1800, "logsOff")
}

void refresh() {
    fetchServerInfo()
    fetchSessions()
    fetchLatest()
    if (!state.wsConnected) wsConnect()
}

void reconnect() { wsConnect() }

private int pollStep() { Math.max(5, (settings.pollSeconds ?: 10) as int) }

void pollTick() {
    int step = pollStep()
    if (!state.wsConnected) fetchSessions()
    state.slowCounter = ((state.slowCounter ?: 0) as int) + step
    if (state.slowCounter >= 300) {
        state.slowCounter = 0
        fetchServerInfo()
        fetchLatest()
        if (!state.wsConnected) wsConnect()
    }
    runIn(step, "pollTick")
}

// ------------------------------------------------------------------ helpers

private void logDebug(String m) { if (settings.logEnable) log.debug m }

private String baseUrl() { "${settings.useSsl ? 'https' : 'http'}://${settings.host}:${settings.port ?: 8096}" }

private String ownDeviceId() { "hubitat-${device.id}" }

private Map authHeaders() {
    String key = settings.apiKey as String
    return ["X-Emby-Token": key,
            "Authorization": "MediaBrowser Client=\"Hubitat\", Device=\"Hubitat\", DeviceId=\"${ownDeviceId()}\", Version=\"1.0\", Token=\"${key}\""]
}

private Map reqParams(String path, Map query = null, Object body = null) {
    Map p = [uri: baseUrl(), path: path, headers: authHeaders(), timeout: 15, contentType: "application/json", ignoreSSLIssues: true]
    if (query) p.query = query
    if (body != null) {
        p.requestContentType = "application/json"
        p.body = (body instanceof String) ? body : JsonOutput.toJson(body)
    }
    return p
}

private void getAsync(String cb, String path, Map query = null, Map data = null) {
    try { asynchttpGet(cb, reqParams(path, query), data) } catch (e) { log.error "GET ${path}: ${e.message}" }
}

private void postAsync(String path, Map query = null, Object body = "{}") {
    try { asynchttpPost("cmdResponse", reqParams(path, query, body), [path: path]) } catch (e) { log.error "POST ${path}: ${e.message}" }
}

void cmdResponse(resp, Map data) {
    if (resp.hasError() || !(resp.status in 200..299)) {
        log.warn "Jellyfin command ${data?.path} failed: HTTP ${resp.status} ${resp.getErrorMessage()}"
    } else {
        logDebug "Jellyfin command ${data?.path} ok"
    }
}

private Object respJson(resp) {
    try { return resp.json } catch (ignored) { }
    try { return new JsonSlurper().parseText(resp.data) } catch (ignored) { }
    return null
}

private boolean okResp(resp, String what) {
    if (resp.hasError() || resp.status != 200) {
        int st = (resp.status ?: 0) as int
        if (st == 401 || st == 403) {
            sendEventIf("serverStatus", "unauthorized")
            log.error "Jellyfin rejected the API key (HTTP ${st})"
        } else {
            state.fails = ((state.fails ?: 0) as int) + 1
            if (state.fails >= 2) sendEventIf("serverStatus", "offline")
        }
        logDebug "${what} failed: HTTP ${resp.status} ${resp.getErrorMessage()}"
        return false
    }
    state.fails = 0
    sendEventIf("serverStatus", "online")
    return true
}

private void sendEventIf(String name, Object value, String unit = null) {
    if (value == null) return
    if (device.currentValue(name)?.toString() != value.toString()) {
        Map e = [name: name, value: value, descriptionText: "${device.displayName} ${name} is ${value}"]
        if (unit) e.unit = unit
        sendEvent(e)
    }
}

// ------------------------------------------------------------------ WebSocket

void wsConnect() {
    if (!settings.host || !settings.apiKey) return
    if (state.wsConnected) state.expectClose = true
    try { interfaces.webSocket.close() } catch (ignored) { }
    // Jellyfin 12 turns the legacy api_key authentication off, which shows up as "403 Forbidden" on the
    // WebSocket handshake. Send the modern credentials too: the Authorization header (headers option)
    // and the ApiKey query parameter. api_key stays in the URL for older servers.
    String key = settings.apiKey as String
    String url = "${settings.useSsl ? 'wss' : 'ws'}://${settings.host}:${settings.port ?: 8096}/socket?ApiKey=${key}&api_key=${key}&deviceId=${ownDeviceId()}"
    logDebug "Connecting WebSocket"
    try {
        interfaces.webSocket.connect([pingInterval: 30, ignoreSSLIssues: true, headers: authHeaders()], url)
    } catch (e) {
        log.warn "WebSocket connect error: ${e.message}"
        scheduleReconnect()
    }
}

void webSocketStatus(String status) {
    logDebug "WebSocket: ${status}"
    if (status.startsWith("status: open")) {
        state.wsConnected = true
        state.wsFails = 0
        state.wsAuthWarned = false
        state.expectClose = false
        sendEventIf("webSocket", "connected")
        wsSend([MessageType: "SessionsStart", Data: "0,${Math.max(500, (settings.wsPushMs ?: 2000) as int)}"])
        runIn(30, "wsKeepAlive")
    } else if (status.startsWith("status: closing")) {
        if (state.expectClose) { state.expectClose = false; return }
        scheduleReconnect()
    } else if (status.startsWith("failure:")) {
        state.expectClose = false
        if ((status.contains("403") || status.contains("401")) && !state.wsAuthWarned) {
            state.wsAuthWarned = true
            log.warn "Jellyfin rejected the WebSocket handshake (${status}). Polling keeps working. Check the API key, the Jellyfin version and any reverse proxy in front of it (it must forward WebSocket upgrades on /socket)."
        }
        scheduleReconnect()
    }
}

private void scheduleReconnect() {
    state.wsConnected = false
    sendEventIf("webSocket", "disconnected")
    int fails = (state.wsFails ?: 0) as int
    state.wsFails = fails + 1
    int delay = Math.min(300, 10 * (1 << Math.min(fails, 5)))
    logDebug "Reconnecting WebSocket in ${delay}s"
    runIn(delay, "wsConnect")
}

private void wsSend(Map m) {
    try { interfaces.webSocket.sendMessage(JsonOutput.toJson(m)) } catch (e) { logDebug "ws send failed: ${e.message}" }
}

void wsKeepAlive() {
    if (state.wsConnected) {
        wsSend([MessageType: "KeepAlive"])
        runIn(30, "wsKeepAlive")
    }
}

void parse(String message) {
    Map msg
    try { msg = new JsonSlurper().parseText(message) as Map } catch (e) { return }
    switch (msg.MessageType) {
        case "Sessions":
            if (msg.Data instanceof List) handleSessions(msg.Data as List)
            break
        case "ForceKeepAlive":
            wsSend([MessageType: "KeepAlive"])
            break
        case "LibraryChanged":
            Map d = (msg.Data instanceof Map) ? (msg.Data as Map) : [:]
            if (d.ItemsAdded) runIn(15, "fetchLatest")
            break
        case "ServerRestarting":
            sendEventIf("serverStatus", "restarting")
            break
        case "ServerShuttingDown":
            sendEventIf("serverStatus", "shuttingDown")
            break
        case "RestartRequired":
            sendEventIf("hasPendingRestart", "true")
            break
        default:
            break
    }
}

// ------------------------------------------------------------------ server info

void fetchServerInfo() { getAsync("serverInfoResponse", "/System/Info") }

void serverInfoResponse(resp, data) {
    if (!okResp(resp, "server info")) return
    Map j = respJson(resp) as Map
    if (!j) return
    sendEventIf("serverName", j.ServerName)
    sendEventIf("serverVersion", j.Version)
    sendEventIf("localAddress", j.LocalAddress)
    sendEventIf("operatingSystem", j.OperatingSystemDisplayName ?: j.OperatingSystem)
    sendEventIf("hasPendingRestart", j.HasPendingRestart ? "true" : "false")
    if (j.HasUpdateAvailable != null) sendEventIf("updateAvailable", j.HasUpdateAvailable ? "true" : "false")
    if (j.Id) device.updateDataValue("serverId", j.Id as String)
    if (j.IsShuttingDown) sendEventIf("serverStatus", "shuttingDown")
}

// ------------------------------------------------------------------ server commands

void refreshLibrary() {
    log.info "Starting Jellyfin library refresh"
    postAsync("/Library/Refresh")
}

void restartServer() {
    if (!settings.allowPower) { log.warn "Enable 'Allow restartServer / shutdownServer commands' in preferences first"; return }
    log.warn "Restarting Jellyfin server"
    postAsync("/System/Restart")
    sendEventIf("serverStatus", "restarting")
}

void shutdownServer() {
    if (!settings.allowPower) { log.warn "Enable 'Allow restartServer / shutdownServer commands' in preferences first"; return }
    log.warn "Shutting down Jellyfin server"
    postAsync("/System/Shutdown")
    sendEventIf("serverStatus", "shuttingDown")
}

// ------------------------------------------------------------------ sessions

void fetchSessions() { getAsync("sessionsResponse", "/Sessions", [activeWithinSeconds: 960]) }

void sessionsResponse(resp, data) {
    if (!okResp(resp, "sessions")) {
        if (((state.fails ?: 0) as int) >= 3) handleSessions([])
        return
    }
    def j = respJson(resp)
    if (j instanceof List) handleSessions(j as List)
}

private void handleSessions(List sessions) {
    String own = ownDeviceId()
    Map byDevice = [:]
    sessions.each { s ->
        String did = s.DeviceId as String
        if (!did || did == own || isIgnored(s as Map)) return
        Map cur = byDevice[did] as Map
        if (cur == null || (s.NowPlayingItem && !cur.NowPlayingItem)) byDevice[did] = s
    }

    Map infos = [:]
    Map sessionMap = [:]
    List newlyActive = []
    Map activated = (state.activatedAt ?: [:]) as Map
    int streams = 0

    byDevice.each { String did, Map s ->
        def cd = getChildDevice(childDni(did))
        if (!cd && shouldCreate(s)) cd = createChild(s)
        sessionMap[did] = s.Id as String
        Map info = sessionInfo(s)
        if (info.transportStatus != "stopped") streams++
        if (cd) {
            String prev = cd.currentValue("transportStatus")
            boolean changed = prev != info.transportStatus
            if (info.transportStatus != "stopped" && (prev == null || prev == "stopped")) {
                newlyActive << did
                activated[did] = now()
            }
            updateChildData(cd, s)
            emit(cd, throttled(did, info, changed))
            infos[did] = info
        }
    }

    // children whose session disappeared are stopped
    getChildDevices().each { cd ->
        String did = cd.getDataValue("deviceId")
        if (!did || byDevice.containsKey(did)) return
        Map info = [_deviceName: (cd.getDataValue("deviceName") ?: did), transportStatus: "stopped", position: 0, progress: 0]
        if (settings.clearOnStop) info += clearedFields()
        boolean changed = cd.currentValue("transportStatus") != "stopped"
        emit(cd, throttled(did, info, changed))
        infos[did] = info
    }

    if (newlyActive) state.activatedAt = activated
    if (state.sessionMap != sessionMap) state.sessionMap = sessionMap
    sendEventIf("activeStreams", streams)
    updateMirror(infos, newlyActive)
}

private void updateMirror(Map infos, List newlyActive) {
    String cur = state.lastActive as String
    String target = cur
    boolean curActive = cur && infos[cur] && infos[cur].transportStatus != "stopped"
    if (newlyActive) {
        target = newlyActive.last()
    } else if (!curActive) {
        List actives = infos.findAll { k, v -> v.transportStatus != "stopped" }.keySet() as List
        if (actives) {
            Map act = (state.activatedAt ?: [:]) as Map
            target = actives.max { (act[it] ?: 0L) as long }
        }
    }
    if (!target || !infos[target]) return
    boolean switched = target != cur
    state.lastActive = target
    Map info = new LinkedHashMap(infos[target] as Map)
    info.activeDevice = info._deviceName ?: ""
    boolean statusChanged = device.currentValue("transportStatus") != info.transportStatus
    emit(null, throttled("__parent__", info, switched || statusChanged))
}

private boolean isIgnored(Map s) {
    String list = settings.ignoreClients
    if (!list) return false
    String hay = "${s.DeviceName ?: ''} ${s.Client ?: ''}".toLowerCase()
    return list.split(",").collect { it.trim().toLowerCase() }.findAll { it }.any { hay.contains(it) }
}

private boolean shouldCreate(Map s) {
    String mode = settings.childMode ?: "playback"
    if (mode == "off") return false
    if (mode == "playback") return s.NowPlayingItem != null
    return s.SupportsRemoteControl == true || s.NowPlayingItem != null
}

private String childDni(String did) { "${device.deviceNetworkId}-${did}" }

private def createChild(Map s) {
    String did = s.DeviceId as String
    try {
        def cd = addChildDevice("ice", "Jellyfin Client", childDni(did),
                [name: "Jellyfin Client", label: "Jellyfin - ${s.DeviceName ?: did}", isComponent: false])
        cd.updateDataValue("deviceId", did)
        log.info "Created child device for ${s.DeviceName} (${s.Client})"
        return cd
    } catch (e) {
        log.error "Could not create child device. Is the 'Jellyfin Client' driver (namespace ice) installed? ${e.message}"
        return null
    }
}

private void updateChildData(cd, Map s) {
    [deviceId: s.DeviceId, deviceName: s.DeviceName, client: s.Client, clientVersion: s.ApplicationVersion,
     userName: s.UserName, supportsRemoteControl: s.SupportsRemoteControl, sessionId: s.Id].each { k, v ->
        if (v != null && cd.getDataValue(k as String) != v.toString()) cd.updateDataValue(k as String, v.toString())
    }
}

// ------------------------------------------------------------------ session -> attributes

private Map clearedFields() {
    return [mediaType: "none", title: "", displayTitle: "", seriesName: "", season: 0, episode: 0, artist: "", album: "",
            year: 0, duration: 0, posterUrl: "", posterHtml: ""]
}

private Integer ticksToSec(t) { t ? (((t as long).intdiv(10000000L)) as Integer) : 0 }

private String mapType(String t) {
    switch (t) {
        case "Movie": return "movie"
        case "Episode": return "episode"
        case "Audio": return "music"
        case "MusicVideo": return "musicVideo"
        case "AudioBook": return "audiobook"
        case "TvChannel": case "LiveTvChannel": case "Program": case "LiveTvProgram": return "liveTV"
        case "Trailer": return "trailer"
        default: return (t ?: "unknown").toLowerCase()
    }
}

private Map sessionInfo(Map s) {
    Map np = s.NowPlayingItem as Map
    Map ps = (s.PlayState ?: [:]) as Map
    Map i = [_deviceName: (s.DeviceName ?: s.DeviceId) as String, userName: (s.UserName ?: "") as String]
    if (ps.VolumeLevel != null) i.volume = ps.VolumeLevel as Integer
    if (ps.IsMuted != null) i.mute = ps.IsMuted ? "muted" : "unmuted"

    if (!np) {
        i.transportStatus = "stopped"
        i.position = 0
        i.progress = 0
        if (settings.clearOnStop) i += clearedFields()
        return i
    }

    String type = np.Type as String
    Integer pos = ticksToSec(ps.PositionTicks)
    Integer dur = ticksToSec(np.RunTimeTicks)
    i.transportStatus = ps.IsPaused ? "paused" : "playing"
    i.mediaType = mapType(type)
    i.title = (np.Name ?: "") as String
    i.seriesName = (np.SeriesName ?: "") as String
    i.season = type == "Episode" ? ((np.ParentIndexNumber ?: 0) as Integer) : 0
    i.episode = type == "Episode" ? ((np.IndexNumber ?: 0) as Integer) : 0
    i.artist = (np.Artists ? (np.Artists as List).join(", ") : (np.AlbumArtist ?: "")) as String
    i.album = (np.Album ?: "") as String
    i.year = (np.ProductionYear ?: 0) as Integer
    i.duration = dur
    i.position = pos
    i.progress = dur > 0 ? (Math.min(100, Math.round(pos * 100.0 / dur)) as Integer) : 0
    i.posterUrl = posterUrl(np)
    i.posterHtml = i.posterUrl ? "<img src='${i.posterUrl}' style='max-width:100%;max-height:100%'>" : ""
    i.displayTitle = buildDisplayTitle(i, type)
    return i
}

private String buildDisplayTitle(Map i, String type) {
    if (type == "Episode") {
        String code = (i.season ? "S${i.season.toString().padLeft(2, '0')}" : "") + (i.episode ? "E${i.episode.toString().padLeft(2, '0')}" : "")
        return [i.seriesName, code, i.title ? "- ${i.title}" : ""].findAll { it }.join(" ")
    }
    if (type == "Audio") return i.artist ? "${i.artist} - ${i.title}" : i.title
    return i.title + (i.year ? " (${i.year})" : "")
}

private String posterUrl(Map np) {
    String id = null
    String tag = null
    if (np.Type == "Episode" && np.SeriesId && np.SeriesPrimaryImageTag) {
        id = np.SeriesId; tag = np.SeriesPrimaryImageTag
    } else if (np.ImageTags?.Primary) {
        id = np.Id; tag = np.ImageTags.Primary
    } else if (np.AlbumId && np.AlbumPrimaryImageTag) {
        id = np.AlbumId; tag = np.AlbumPrimaryImageTag
    } else if (np.SeriesId && np.SeriesPrimaryImageTag) {
        id = np.SeriesId; tag = np.SeriesPrimaryImageTag
    }
    if (!id) return ""
    String url = "${baseUrl()}/Items/${id}/Images/Primary?maxHeight=450&quality=90&tag=${tag}"
    if (settings.appendApiKey) url += "&api_key=${settings.apiKey}"
    return url
}

// ------------------------------------------------------------------ event emission

private String unitFor(String k) { [position: "s", duration: "s", progress: "%"][k] }

private Map throttled(String key, Map info, boolean force) {
    Map out = new LinkedHashMap(info)
    if (out.position == null) return out
    int step = (settings.positionStepSec != null ? settings.positionStepSec : 30) as int
    Map rep = (state.posReported ?: [:]) as Map
    Integer last = rep[key] as Integer
    int pos = out.position as int
    boolean due = force || last == null || (step > 0 && Math.abs(pos - last) >= step)
    if (due) {
        rep[key] = pos
        state.posReported = rep
    } else {
        out.remove("position")
        out.remove("progress")
    }
    return out
}

private void emit(cd, Map info) {
    def dev = cd ?: device
    List evs = []
    info.each { String k, v ->
        if (k.startsWith("_") || v == null) return
        if (dev.currentValue(k)?.toString() != v.toString()) {
            Map e = [name: k, value: v, descriptionText: "${dev.displayName} ${k} is ${v}"]
            String u = unitFor(k)
            if (u) e.unit = u
            evs << e
        }
    }
    if (!evs) return
    // transportStatus last, so rules triggered by it already see title/poster etc.
    Map ts = evs.find { it.name == "transportStatus" }
    if (ts) { evs.remove(ts); evs << ts }
    if (cd) cd.parse(evs) else evs.each { sendEvent(it) }
}

// ------------------------------------------------------------------ commands from children / parent

void play() { forward("play") }
void pause() { forward("pause") }
void stop() { forward("stop") }
void nextTrack() { forward("nextTrack") }
void previousTrack() { forward("previousTrack") }
void rewind() { forward("rewind") }
void fastForward() { forward("fastForward") }
void mute() { forward("mute") }
void unmute() { forward("unmute") }
void volumeUp() { forward("volumeUp") }
void volumeDown() { forward("volumeDown") }
void setVolume(volumelevel) { forward("setVolume", volumelevel) }

private void forward(String cmd, Object arg = null) {
    String did = state.lastActive as String
    if (!did) { log.warn "No active Jellyfin client yet"; return }
    childCommand(did, cmd, arg)
}

void childCommand(String did, String cmd, Object arg = null) {
    String sid = (state.sessionMap ?: [:])[did]
    if (!sid) { log.warn "No active Jellyfin session for ${did}"; return }
    String s = "/Sessions/${sid}"
    switch (cmd) {
        case "play": postAsync("${s}/Playing/Unpause"); break
        case "pause": postAsync("${s}/Playing/Pause"); break
        case "stop": postAsync("${s}/Playing/Stop"); break
        case "nextTrack": postAsync("${s}/Playing/NextTrack"); break
        case "previousTrack": postAsync("${s}/Playing/PreviousTrack"); break
        case "mute": postAsync("${s}/Command/Mute"); break
        case "unmute": postAsync("${s}/Command/Unmute"); break
        case "volumeUp": postAsync("${s}/Command/VolumeUp"); break
        case "volumeDown": postAsync("${s}/Command/VolumeDown"); break
        case "setVolume":
            int v = Math.max(0, Math.min(100, (arg ?: 0) as int))
            postAsync("${s}/Command", null, [Name: "SetVolume", Arguments: [Volume: "${v}"]])
            break
        case "seek":
            postAsync("${s}/Playing/Seek", [seekPositionTicks: ((arg ?: 0) as long) * 10000000L])
            break
        case "rewind": childSeekRelative(did, -10); break
        case "fastForward": childSeekRelative(did, 30); break
        case "message":
            postAsync("${s}/Message", null, [Header: "Hubitat", Text: "${arg}", TimeoutMs: 8000])
            break
        default: log.warn "Unknown command ${cmd}"
    }
}

private void childSeekRelative(String did, int delta) {
    getAsync("relSeekResponse", "/Sessions", [activeWithinSeconds: 960], [did: did, delta: delta])
}

void relSeekResponse(resp, Map data) {
    if (!okResp(resp, "seek")) return
    def j = respJson(resp)
    if (!(j instanceof List)) return
    Map s = (j as List).find { it.DeviceId == data.did } as Map
    long ticks = (s?.PlayState?.PositionTicks ?: 0L) as long
    long target = Math.max(0L, ticks + ((data.delta as long) * 10000000L))
    childCommand(data.did as String, "seek", target.intdiv(10000000L))
}

// ------------------------------------------------------------------ latest added items

void fetchLatest() {
    List types = (settings.latestTypes ?: ["Movie", "Episode"]) as List
    getAsync("latestResponse", "/Items", [
        SortBy: "DateCreated", SortOrder: "Descending", IncludeItemTypes: types.join(","), Recursive: true,
        Limit: 5, IsMissing: false, EnableUserData: false,
        Fields: "DateCreated,ProductionYear,MediaStreams,MediaSources"])
}

void latestResponse(resp, data) {
    if (!okResp(resp, "latest items")) return
    Map j = respJson(resp) as Map
    List items = (j?.Items ?: []) as List
    List entries = items.collect { item -> latestEntry(item as Map) }

    List prevIds = state.latestIds as List
    state.latestIds = entries.collect { it.id }
    state.latestItems = entries

    (1..5).each { int n ->
        sendEventIf("latest${n}", n <= entries.size() ? latestText(entries[n - 1] as Map) : "")
    }
    sendEventIf("latestItemsHtml", latestHtml(entries))
    sendEventIf("latestItemsJson", JsonOutput.toJson(entries.collect { [name: it.name, type: it.type, audio: it.audio, subs: it.subs] }))

    if (prevIds != null) {
        List fresh = entries.findAll { !prevIds.contains(it.id) }
        fresh.reverse().each { e ->
            log.info "New ${e.type} added: ${e.name}"
            sendEvent(name: "lastAddedType", value: e.type, descriptionText: "${device.displayName} lastAddedType is ${e.type}")
            sendEvent(name: "lastAddedItem", value: e.name, isStateChange: true,
                      descriptionText: "New ${e.type} added: ${e.name}", data: JsonOutput.toJson(e))
        }
    }
}

private Map latestEntry(Map item) {
    List streams = (item.MediaStreams ?: (item.MediaSources ? item.MediaSources[0]?.MediaStreams : null) ?: []) as List
    String type = item.Type as String
    String name
    if (type == "Episode") {
        String code = (item.ParentIndexNumber != null ? "S${item.ParentIndexNumber.toString().padLeft(2, '0')}" : "") +
                      (item.IndexNumber != null ? "E${item.IndexNumber.toString().padLeft(2, '0')}" : "")
        name = [item.SeriesName, code, item.Name ? "- ${item.Name}" : ""].findAll { it }.join(" ")
    } else {
        name = "${item.Name}" + (item.ProductionYear ? " (${item.ProductionYear})" : "")
    }
    return [id: item.Id as String, type: mapType(type), name: name,
            added: (item.DateCreated ?: "").toString().take(10),
            audio: langs(streams, "Audio"), subs: langs(streams, "Subtitle")]
}

private List langs(List streams, String type) {
    return streams.findAll { it.Type == type }.collect { ((it.Language ?: "und") as String).toLowerCase() }.unique()
}

private String latestText(Map e) {
    return "${e.name} [${e.type}] | audio: ${e.audio ? e.audio.join(', ') : '-'} | sub: ${e.subs ? e.subs.join(', ') : '-'}"
}

private String esc(String s) { (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") }

private String latestHtml(List entries) {
    String h = ""
    entries.each { e ->
        String part = "<b>${esc(e.name as String)}</b><br><small>${e.type} - audio: ${e.audio ? e.audio.join(', ') : '-'} - sub: ${e.subs ? e.subs.join(', ') : '-'}</small>"
        String next = h ? h + "<br>" + part : part
        if (next.length() <= 1000) h = next
    }
    return h
}
