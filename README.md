# Jellyfin Connector for Hubitat

Bring your [Jellyfin](https://jellyfin.org) media server into [Hubitat Elevation](https://hubitat.com). Know what is playing (movie, episode, or music), on which device, and react to play / pause / stop in Rule Machine or any other app. Control playback from Hubitat, show the poster on a dashboard tile, and get notified when new media is added.

> This is a community project and is not affiliated with or endorsed by Jellyfin or Hubitat.

## Features

- **Server discovery**: finds Jellyfin on your network (HTTP subnet scan, plus UDP broadcast where it works) or lets you enter the address manually.
- **Real-time updates over WebSocket**, with automatic reconnect and **polling as a fallback** while the WebSocket is down.
- **One child device per Jellyfin client** (TV, phone, browser, ...), created automatically the first time a client plays something.
- **A parent "server" device that mirrors the most recently active client**, so a single device is enough for simple rules.
- **Playback info as real attributes** (usable in Rule Machine, Dashboards, webCoRE, ...): status, media type, title, series / season / episode, artist / album, position, progress, poster, user, and more.
- **Playback control**: play (resume), pause, stop, next / previous, rewind / fast forward, seek, volume / mute, and on-screen messages.
- **Dashboard poster**: poster URL and a ready-to-use `<img>` HTML attribute.
- **Server information**: name, version, OS, status, pending restart, active streams, WebSocket state.
- **Server commands**: library refresh, restart, shutdown (restart / shutdown are disabled until you enable them).
- **New media event**: `lastAddedItem` fires when something new is added to your library.
- **Latest 5 added items** with their **audio languages and subtitle languages**.

## Requirements

- Hubitat Elevation hub on the same network as the Jellyfin server.
- A Jellyfin server (tested with the standard HTTP API on port 8096).
- A Jellyfin **API key** (created by an administrator).

## Installation

You need to add three code files to your hub. Namespace is `ice` in all of them (if you change it, change it in all three files, including the `addChildDevice(...)` calls).

| File | Where it goes in Hubitat |
|------|--------------------------|
| `drivers/jellyfin-server-driver.groovy` | **Drivers Code** > New Driver |
| `drivers/jellyfin-client-driver.groovy` | **Drivers Code** > New Driver |
| `apps/jellyfin-connector-app.groovy` | **Apps Code** > New App |

For each file: open the page, click **Import** and paste the raw GitHub URL (or paste the code), then **Save**.

Raw URL format:
`https://raw.githubusercontent.com/YOUR_USER/YOUR_REPO/main/<path-to-file>`

## Setup

1. In Jellyfin, open **Dashboard > API Keys** and create a key (for example, named "Hubitat"). Copy it.
2. In Hubitat go to **Apps > Add user app > Jellyfin Connector**.
3. Click **Discover Jellyfin servers on the network**, wait about 15 seconds (the page refreshes by itself), and pick your server. If nothing is found, type the server IP and port manually.
4. Paste the API key and press **Test connection**. You should see the server name and version.
5. Press **Done**. A **Jellyfin Server** device is created and connects.
6. Play something on any Jellyfin client. A **Jellyfin - <device name>** child device appears.

## Devices

### Jellyfin Server (parent)

Mirrors the **most recently active client**. A client becomes "active" when it goes from stopped to playing or paused. If it stops while another client is still playing, the parent switches to that one.

Server attributes:

| Attribute | Description |
|-----------|-------------|
| `serverStatus` | `online`, `offline`, `unauthorized`, `restarting`, `shuttingDown` |
| `serverName`, `serverVersion`, `localAddress`, `operatingSystem` | From `/System/Info` |
| `hasPendingRestart`, `updateAvailable` | `true` / `false` (when Jellyfin reports them) |
| `webSocket` | `connected` / `disconnected` |
| `activeStreams` | Number of clients currently playing or paused |

Library attributes:

| Attribute | Description |
|-----------|-------------|
| `lastAddedItem` | Title of the newest item. **Fires an event for every newly added item**, even if the title repeats. The event `data` holds JSON (id, type, name, added date, audio, subs). |
| `lastAddedType` | Type of the newest item |
| `latest1` ... `latest5` | The five most recently added items, newest first, e.g. `Inception (2010) [movie] \| audio: eng, tur \| sub: eng` |
| `latestItemsHtml` | The same list as small HTML (for dashboards) |
| `latestItemsJson` | The same list as compact JSON (`name`, `type`, `audio`, `subs`) |

The full list (including added date) is also in the device's `state.latestItems`. Language values are the language codes stored in the media file (for example `eng`, `tur`); `und` means unknown. On the first fetch after startup no "new item" events are fired.

Plus all the playback attributes and commands listed below.

### Jellyfin Client (child)

One per Jellyfin client. Capabilities: `MediaTransport`, `AudioVolume`, `Refresh`.

| Attribute | Description |
|-----------|-------------|
| `transportStatus` | `playing`, `paused`, `stopped` |
| `mediaType` | `movie`, `episode`, `music`, `musicVideo`, `audiobook`, `liveTV`, `trailer`, `none` |
| `title` | Item name (the episode name for episodes) |
| `displayTitle` | Friendly title, e.g. `Show S01E02 - Name`, `Artist - Track`, `Movie (2010)` |
| `seriesName`, `season`, `episode` | For episodes (`season` and `episode` are `0` otherwise) |
| `artist`, `album` | For music |
| `year` | Production year (`0` if unknown) |
| `position`, `duration` | Seconds |
| `progress` | Percent |
| `posterUrl`, `posterHtml` | Poster image URL, and an `<img>` tag for it |
| `userName` | Jellyfin user playing |
| `volume`, `mute` | When the client reports them |

Playback attributes of the same names exist on the parent device (mirroring the active client), plus `activeDevice` (name of the client being mirrored).

Notes:

- The events are sent so that `transportStatus` is **always the last** one, so a rule triggered by it already sees the updated title, poster, etc.
- `position` and `progress` are updated on state changes and then every **30 seconds** by default (configurable), to keep the event log small.
- When playback stops, the last played title, type and poster stay (only `transportStatus`, `position` and `progress` reset). Enable **Clear title/poster/etc. when playback stops** if you prefer them cleared.

## Commands

Client (and parent, forwarded to the active client):

| Command | What it does |
|---------|--------------|
| `play` | Resumes a **paused** session (it cannot start new media) |
| `pause`, `stop` | Pause or stop playback |
| `nextTrack`, `previousTrack` | Next or previous item |
| `rewind`, `fastForward` | Jump back 10 s / forward 30 s |
| `seek(seconds)` | Jump to an absolute position |
| `setVolume`, `volumeUp`, `volumeDown`, `mute`, `unmute` | Volume control |
| `displayMessage(text)` | Show a message on the client screen |

Remote control only works for clients that support it (most official Jellyfin apps do, some DLNA / basic clients do not).

Parent only:

| Command | What it does |
|---------|--------------|
| `refresh` | Re-read server info, sessions and latest items; reconnect WebSocket if needed |
| `reconnect` | Reconnect the WebSocket |
| `refreshLibrary` | Start a library scan |
| `restartServer`, `shutdownServer` | Restart / shut down Jellyfin. **Disabled unless "Allow restartServer / shutdownServer commands" is enabled** in the device preferences |
| `setConnection` | Used by the app to push host, port, HTTPS and API key |

## Preferences (Jellyfin Server device)

| Preference | Default | Description |
|------------|---------|-------------|
| Server host / IP, Port, Use HTTPS, API key | | Connection settings (filled in by the app) |
| WebSocket session push interval (ms) | 2000 | How often Jellyfin pushes session updates |
| Fallback polling interval (s) | 10 | Used only while the WebSocket is down |
| Update position/progress every N seconds | 30 | `0` = only on state change |
| Child devices | Create when a client first plays something | Or: for every remote-controllable client, or never automatically |
| Ignore clients | empty | Comma-separated; matches device or client name (case-insensitive) |
| Item types for "latest added" | Movie, Episode | `Audio` is available too (albums can flood the list, so it is off by default) |
| Clear title/poster/etc. when playback stops | off | |
| Append API key to poster URLs | off | Only needed if posters do not load without it |
| Allow restartServer / shutdownServer commands | off | Safety switch |
| Enable debug logging | on | Switches itself off after 30 minutes |

## Examples

**Dim the lights when a movie starts, restore when it stops (Rule Machine):**

- Trigger: *Jellyfin - Living Room TV* `transportStatus` changed
- IF `transportStatus` is `playing` AND `mediaType` is `movie` THEN dim lights
- IF `transportStatus` is `paused` THEN raise lights a bit
- IF `transportStatus` is `stopped` THEN restore lights

**Notify when new media arrives:**

- Trigger: *Jellyfin Server* custom attribute `lastAddedItem` changed
- Action: send notification with `%value%` (or read `lastAddedType`).

**Dashboard poster:**

- Add an **Image** tile and select the `posterUrl` attribute, or
- add an **Attribute** tile and select `posterHtml`.

## How it works

- The app only does discovery, tests the connection and creates / configures the parent device.
- The parent driver keeps a WebSocket open to `ws://<server>/socket` and asks Jellyfin to push the session list (`SessionsStart`). It also listens for `LibraryChanged`, `ServerRestarting` and `ServerShuttingDown`. If the WebSocket drops, it reconnects with back-off and polls `/Sessions` meanwhile. Every 5 minutes it refreshes server info and the latest items as a safety net.
- Commands are sent to Jellyfin's `/Sessions/{id}/Playing/...` and `/Sessions/{id}/Command/...` endpoints.
- If the server stops answering for a few polls, all children are set to `stopped`.

## Troubleshooting

- **Discovery finds nothing**: the scan covers the hub's own /24 subnet on the port in the "Port" field (default 8096), over plain HTTP. Use manual IP entry if Jellyfin is on another subnet, another port, or HTTPS only. The UDP broadcast part depends on how the hub delivers UDP replies and may not work on your setup; that is expected.
- **`serverStatus` is `unauthorized`**: the API key is wrong or was deleted.
- **No child device appears**: by default children are created on the first playback. Check the *Ignore clients* preference and that the `Jellyfin Client` driver is installed with the same namespace.
- **WebSocket stays disconnected**: polling takes over automatically. Check that the server is reachable from the hub and, if you use a reverse proxy, that it forwards WebSocket upgrades on `/socket`.
- **Posters do not show**: poster URLs point to your Jellyfin server and only load on devices that can reach it. If Jellyfin requires authentication for images on your setup, enable *Append API key to poster URLs* (the key will then be visible in the attribute).
- Turn on debug logging in the parent device preferences and check **Logs**.

## Limitations

- `play` resumes a paused session; it cannot start new media.
- The "latest added" list is **not grouped**: adding a whole season can fill the five slots with episodes of one show.
- One session per Jellyfin device id is tracked (if the same device runs two apps, the one that is playing wins).
- Discovery scan is IPv4 /24 and HTTP only.

## Security notes

- The API key is stored in the parent device's preferences on your hub. Anyone with access to your hub's admin UI can read it.
- Do not expose the Hubitat dashboard with poster URLs that include the API key (`appendApiKey`) outside your network.

## Contributing

Issues and pull requests are welcome. If you report a bug, please include the Hubitat firmware version, the Jellyfin version, and the relevant log lines (with debug logging on).

## License

MIT. See `LICENSE`.
