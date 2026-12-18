/*
 * Jellyfin Client (child driver)
 *
 * One device per Jellyfin client (TV, phone, browser ...). Created and updated by the "Jellyfin Server"
 * parent driver; all commands are forwarded to the parent, which talks to Jellyfin.
 */
metadata {
    definition(name: "Jellyfin Client", namespace: "ice", author: "Ice") {
        capability "MediaTransport"
        capability "AudioVolume"
        capability "Refresh"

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

        command "seek", [[name: "Seconds*", type: "NUMBER"]]
        command "displayMessage", [[name: "Text*", type: "STRING"]]
    }

    preferences {
        input name: "txtEnable", type: "bool", title: "Log playback state changes", defaultValue: true
    }
}

void installed() { }

void parse(String description) { }

// events pushed by the parent driver
void parse(List events) {
    events.each { Map evt ->
        sendEvent(evt)
        if (settings.txtEnable != false && evt.name == "transportStatus") log.info evt.descriptionText
    }
}

private String did() { device.getDataValue("deviceId") }

private void cmd(String c, Object arg = null) {
    if (!parent) { log.warn "No parent device"; return }
    parent.childCommand(did(), c, arg)
}

void play() { cmd("play") }
void pause() { cmd("pause") }
void stop() { cmd("stop") }
void nextTrack() { cmd("nextTrack") }
void previousTrack() { cmd("previousTrack") }
void rewind() { cmd("rewind") }
void fastForward() { cmd("fastForward") }
void mute() { cmd("mute") }
void unmute() { cmd("unmute") }
void volumeUp() { cmd("volumeUp") }
void volumeDown() { cmd("volumeDown") }
void setVolume(volumelevel) { cmd("setVolume", volumelevel) }
void seek(seconds) { cmd("seek", seconds) }
void displayMessage(text) { cmd("message", text) }

void refresh() { parent?.refresh() }
