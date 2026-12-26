/*
 * Jellyfin Connector (Hubitat app)
 *
 * - Discovers Jellyfin servers on the LAN (UDP broadcast, port 7359) or takes a manual address
 * - Tests the API key
 * - Creates / updates the "Jellyfin Server" parent device (driver: Jellyfin Server)
 *
 * The parent device then creates one "Jellyfin Client" child device per Jellyfin client by itself.
 * Namespace "ice" must match the driver files.
 */

definition(
    name: "Jellyfin Connector",
    namespace: "ice",
    author: "Ice",
    description: "Discover a Jellyfin server and add it to Hubitat as a virtual device",
    category: "Convenience",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: "",
    singleInstance: true
)

preferences {
    page(name: "mainPage")
}

// ------------------------------------------------------------------ UI

def mainPage() {
    dynamicPage(name: "mainPage", title: "Jellyfin Connector", install: true, uninstall: true,
                refreshInterval: state.discovering ? 4 : 0) {

        section("1) Find the server") {
            input "btnDiscover", "button", title: "Discover Jellyfin servers on the network"
            if (state.discovering) paragraph "Searching..."
            Map found = (state.servers ?: [:]) as Map
            if (found) {
                Map opts = [:]
                found.each { k, v -> opts[k] = "${v.name} (${v.url})" }
                input "selectedServer", "enum", title: "Discovered servers", options: opts, submitOnChange: true, required: false
            } else if (!state.discovering) {
                paragraph "Nothing discovered yet. You can also enter the address manually below."
            }
        }

        section("2) Connection") {
            input "manualHost", "text", title: "Server IP / hostname (leave empty to use the discovered server)", required: false
            input "manualPort", "number", title: "Port", defaultValue: 8096, required: false
            input "useSsl", "bool", title: "Use HTTPS (manual address only)", defaultValue: false
            input "apiKey", "password", title: "API key (Jellyfin Dashboard > API Keys)", required: true
            input "btnTest", "button", title: "Test connection"
            if (state.testResult) paragraph state.testResult
        }

        section("3) Device") {
            input "deviceLabel", "text", title: "Name of the server device", defaultValue: "Jellyfin Server", required: true
            def dev = getChildDevice(serverDni())
            paragraph dev ? "Device exists: ${dev.displayName}. Press Done to push changed connection settings to it."
                          : "The device will be created when you press Done."
        }
    }
}

def appButtonHandler(String btn) {
    switch (btn) {
        case "btnDiscover": discoverServers(); break
        case "btnTest": testConnection(); break
    }
}

// ------------------------------------------------------------------ lifecycle

def installed() { ensureDevice() }
def updated() { ensureDevice() }

private String serverDni() { "jellyfin-server-${app.id}" }

private Map resolveConnection() {
    if (settings.manualHost) {
        return [host: settings.manualHost.toString().trim(), port: (settings.manualPort ?: 8096) as Integer, ssl: (settings.useSsl ?: false) as Boolean]
    }
    Map s = (state.servers ?: [:])[settings.selectedServer]
    if (s) return [host: s.host, port: s.port as Integer, ssl: s.ssl as Boolean]
    return null
}

private void ensureDevice() {
    Map c = resolveConnection()
    if (!c || !settings.apiKey) {
        log.warn "Jellyfin Connector: choose/enter a server and an API key first"
        return
    }
    String dni = serverDni()
    def dev = getChildDevice(dni)
    String label = settings.deviceLabel ?: "Jellyfin Server"
    if (!dev) {
        try {
            dev = addChildDevice("ice", "Jellyfin Server", dni, [name: "Jellyfin Server", label: label, isComponent: false])
            log.info "Created ${label}"
        } catch (e) {
            log.error "Could not create the device. Is the 'Jellyfin Server' driver (namespace ice) installed? ${e.message}"
            return
        }
    } else if (dev.label != label) {
        dev.setLabel(label)
    }
    dev.setConnection(c.host, "${c.port}", "${c.ssl}", settings.apiKey as String)
}

// ------------------------------------------------------------------ discovery

private void discoverServers() {
    state.servers = [:]
    state.discovering = true
    state.scanNext = 255   // cancels a scan that may still be running from an earlier click
    sendDiscovery()
    runIn(2, "sendDiscovery")
    runIn(6, "scanIfNothingFound")
}

// The HTTP scan is only a fallback: it starts when the UDP broadcast found nothing within 6 seconds.
void scanIfNothingFound() {
    if (state.servers) { state.discovering = false; return }
    startScan()
    runIn(35, "stopDiscovery")
}

void sendDiscovery() {
    sendHubCommand(new hubitat.device.HubAction("who is JellyfinServer?", hubitat.device.Protocol.LAN,
        [type: hubitat.device.HubAction.Type.LAN_TYPE_UDPCLIENT,
         destinationAddress: "255.255.255.255:7359",
         callback: "discoveryResponse"]))
}

void stopDiscovery() { state.discovering = false }

void discoveryResponse(resp) {
    List<String> candidates = rawCandidates(resp)
    log.debug "Jellyfin discovery raw response: ${candidates}"
    Map info = null
    for (String c : candidates) {
        info = parseUdpJson(c)
        if (info) break
    }
    if (!info) { log.warn "Jellyfin discovery: unparsable response: ${candidates}"; return }
    def m = (info.Address.toString() =~ /^(https?):\/\/([^:\/]+)(?::(\d+))?/)
    if (!m.find()) return
    String scheme = m.group(1)
    String host = m.group(2)
    Integer port = m.group(3) ? (m.group(3) as Integer) : (scheme == "https" ? 443 : 80)
    String id = (info.Id ?: "${host}:${port}") as String
    Map servers = (state.servers ?: [:]) as Map
    servers[id] = [name: (info.Name ?: "Jellyfin") as String, host: host, port: port, ssl: scheme == "https", url: info.Address as String]
    state.servers = servers
    log.info "Jellyfin discovered: ${info.Name} at ${info.Address}"
}

// Collects every string the response object might carry the payload in.
private List<String> rawCandidates(resp) {
    List<String> out = []
    ["body", "payload", "description", "data", "headers"].each { String k ->
        try {
            def v = (resp instanceof Map) ? resp[k] : resp."${k}"
            if (v) out << v.toString()
        } catch (ignored) { }
    }
    // Hubitat LAN description string looks like "...,payload:7B2241...,"
    new ArrayList<String>(out).each { String s ->
        def pm = (s =~ /payload:([0-9A-Fa-f]+)/)
        if (pm.find()) out << pm.group(1)
    }
    return out
}

private Map parseUdpJson(String raw) {
    if (!raw) return null
    for (String cand : [raw, tryHexDecode(raw), tryBase64Decode(raw)]) {
        if (!cand) continue
        int a = cand.indexOf("{")
        int b = cand.lastIndexOf("}")
        if (a < 0 || b <= a) continue
        try {
            def j = new groovy.json.JsonSlurper().parseText(cand.substring(a, b + 1))
            if (j instanceof Map && j.Address) return j as Map
        } catch (ignored) { }
    }
    return null
}

private String tryHexDecode(String s) {
    try { return new String(s.decodeHex()) } catch (ignored) { return "" }
}

private String tryBase64Decode(String s) {
    try { return new String(s.decodeBase64()) } catch (ignored) { return "" }
}

// ------------------------------------------------------------------ discovery by HTTP subnet scan
// Does not depend on UDP: asks every address of the hub's /24 for /System/Info/Public (no auth needed).

private void startScan() {
    String ip = location.hub?.localIP
    if (!ip || ip.split("\\.").size() != 4) { log.warn "Jellyfin scan: hub IP unknown"; state.discovering = false; return }
    state.scanPrefix = ip.substring(0, ip.lastIndexOf(".") + 1)
    state.scanNext = 1
    log.info "Jellyfin scan: ${state.scanPrefix}1-254 on port ${(settings.manualPort ?: 8096)}"
    scanBatch()
}

void scanBatch() {
    String prefix = state.scanPrefix
    int from = (state.scanNext ?: 255) as int
    if (!prefix || from > 254) return
    // Hubitat warns at ~23 and errors at 25+ pending async HTTP requests per app, so: 20 requests, 2 s timeout, one batch every 2 s.
    int to = Math.min(254, from + 19)
    int port = (settings.manualPort ?: 8096) as int
    (from..to).each { int n ->
        try {
            asynchttpGet("scanResponse",
                [uri: "http://${prefix}${n}:${port}", path: "/System/Info/Public", timeout: 2, contentType: "application/json"],
                [host: "${prefix}${n}".toString(), port: port])
        } catch (ignored) { }
    }
    state.scanNext = to + 1
    if (to < 254) runIn(2, "scanBatch")
}

void scanResponse(resp, Map data) {
    if (resp.hasError() || resp.status != 200) return
    def j = null
    try { j = resp.json } catch (ignored) { return }
    if (!(j instanceof Map) || !j.Id) return
    if (!((j.ProductName ?: "").toString().toLowerCase().contains("jellyfin"))) return
    String host = data.host as String
    Integer port = data.port as Integer
    Map servers = (state.servers ?: [:]) as Map
    servers[j.Id as String] = [name: (j.ServerName ?: "Jellyfin") as String, host: host, port: port, ssl: false, url: "http://${host}:${port}".toString()]
    state.servers = servers
    log.info "Jellyfin found by scan: ${j.ServerName} at ${host}:${port}"
}

// ------------------------------------------------------------------ connection test

private void testConnection() {
    Map c = resolveConnection()
    if (!c) { state.testResult = "No server selected or entered."; return }
    if (!settings.apiKey) { state.testResult = "Enter the API key first."; return }
    String base = "${c.ssl ? 'https' : 'http'}://${c.host}:${c.port}"
    try {
        httpGet([uri: base, path: "/System/Info", headers: authHeaders(settings.apiKey as String), timeout: 10, ignoreSSLIssues: true]) { r ->
            state.testResult = r.status == 200 ? "OK: ${r.data?.ServerName} (Jellyfin ${r.data?.Version})" : "Failed: HTTP ${r.status}"
        }
    } catch (e) {
        state.testResult = "Failed: ${e.message}"
    }
}

private Map authHeaders(String key) {
    return ["X-Emby-Token": key,
            "Authorization": "MediaBrowser Client=\"Hubitat\", Device=\"Hubitat\", DeviceId=\"hubitat-connector\", Version=\"1.0\", Token=\"${key}\""]
}
