# Using Dialbird with Dispatcharr

[Dispatcharr](https://github.com/Dispatcharr/Dispatcharr) is an open-source, self-hosted IPTV stream and EPG manager. It usually runs in Docker on a NAS or home server, on port `9191`. It lets you build a curated channel lineup from your own provider accounts: numbers, names, groups, logos, guide mapping and stream failover.

Dialbird 3.1.0 and later can connect to Dispatcharr as a native **Dispatcharr** source. Dispatcharr stays the single source of truth for your lineup, and Dialbird follows it automatically, much like an HDHomeRun network tuner.

> Dialbird does not include or supply any channels. Dispatcharr and the provider accounts behind it are yours to configure and must be legally authorized.

---

## 1. Connect Dialbird to Dispatcharr

1. In Dialbird, open **Settings**, go to the sources list, and choose **Add Dispatcharr**. You can also choose it during onboarding, or from the LAN phone setup page.
2. Enter the **Dispatcharr server URL**, for example `http://192.168.1.50:9191`.
   - If you leave out the scheme, `http://` is assumed. `192.168.1.50:9191` also works.
   - A reverse-proxy URL with a path prefix works too, for example `https://tv.example.com/dispatcharr`.
   - You can paste a Dispatcharr output URL, and Dialbird reduces it to the server base. Accepted forms are `.../output/m3u`, `.../output/m3u/<profile>`, `.../output/epg`, `.../hdhr/...`, `.../get.php`, `.../player_api.php`, `.../xmltv.php` and `.../api/core/version/`. A profile name in an `/output/m3u/<profile>` URL is picked up automatically.
   - URLs that contain a username or password (`user@host`), a fragment, or a scheme other than `http`/`https` are rejected.
3. Optional: set a **Channel profile**.
   - Leave it blank to get all channels, or enter the exact name of a Dispatcharr channel profile to get only that profile's channels. Dialbird then uses `/output/m3u/<profile>` and `/output/epg/<profile>`.
   - The profile is ignored when XC credentials are set. In that case, the Dispatcharr user decides which channels you get.
4. Optional: set an **XC username** and **XC password**.
   - Only needed when Dispatcharr requires a user account, for example for access from outside your home network. Enter both or neither.
   - With credentials, Dialbird uses Dispatcharr's Xtream-compatible endpoints (`get.php` and `xmltv.php`). Streams then come from `/live/<user>/<password>/<id>`.
   - Credentials are stored encrypted on the device with the Android Keystore.
5. Choose **Test connection**. On success, Dialbird shows the Dispatcharr version, its tuner count (when available), and the number of channels it found. On failure, it explains why (see [Troubleshooting](#6-troubleshooting)).
6. Save. Dialbird syncs the channels and the guide.

### Find on network

**Find on network** looks for Dispatcharr servers on your LAN. Dispatcharr's HDHomeRun emulation does **not** answer SiliconDust UDP discovery, so Dialbird probes port `9191` (and any explicit port) on two kinds of hosts:
- hosts that answered HDHomeRun UDP discovery;
- hosts of sources you have already configured on your private LAN.

Each probe tries Dispatcharr's version endpoint and `discover.json`. Dialbird makes at most 16 probes, waits about 1.5 s for each, and only probes private-LAN addresses.

If nothing is found, type the address manually.

---

## 2. What Dialbird keeps from Dispatcharr

Dialbird imports Dispatcharr's M3U output **without any smart rewriting**:

| Dispatcharr setting | What Dialbird does |
| :--- | :--- |
| Channel number (`tvg-chno`) | Kept as the channel number. Decimal numbers such as `102.5` are shown as `102`. |
| Channel name | Kept unchanged. Dialbird's display-title cleanup is skipped. |
| Channel group (`group-title`) | Kept as the group. Smart categorization into Local / Sports / News / etc. is skipped. |
| Logo | Kept, including Dispatcharr's cached logos on your Dispatcharr server. |
| Channel order | Kept in Dispatcharr's M3U order. |
| Guide (EPG) | Read from Dispatcharr's EPG output for the same profile or user. |
| Stream failover | Left to Dispatcharr. Dialbird never hops from one Dispatcharr channel to another on a stall, because Dispatcharr already fails over between its own provider streams. |

Dialbird also leaves Dispatcharr channels alone in two other ways:
- The **country filter** never hides them.
- Cross-source duplicate merging never touches them.

Dialbird still derives hidden metadata (call sign, network, quality) from names and groups. It uses this only for sports matching, search, parental rules and Multi-View. That metadata is never displayed in place of Dispatcharr's values.

Channel IDs are tied to Dispatcharr's channel UUID, or to the stream ID in XC mode. As a result, favorites, reminders, recordings and Continue Watching survive renumbering and renaming in Dispatcharr.

Dispatcharr sources provide **live TV and guide data only**. Catch-up and VOD entries are not imported from Dispatcharr.

---

## 3. Automatic change pickup

You do not need to re-sync by hand after editing your lineup in Dispatcharr.

| When | What happens |
| :--- | :--- |
| App in the foreground | About **3 seconds** after Dialbird comes to the foreground, and then every **5 minutes**, it downloads the Dispatcharr M3U and compares its fingerprint with the last sync. |
| Lineup changed (numbers, names, groups, logos, order, profile/user) | A full refresh of that source runs: channels plus guide. |
| Lineup unchanged, guide **3 hours** old or older | A guide-only refresh runs. |
| Full catalog sync (manual, at launch, or scheduled) | The Dispatcharr source is fully re-synced. |
| Guide-only sync (manual, at launch, or scheduled with the **EPG Guide Only** scope) | The same fingerprint check runs first, so lineup changes are still applied, and then the guide is refreshed. |
| Playback, Cast or a recording is active | The catalog rebuild waits for the next check, so nothing is reshuffled mid-show. The foreground watcher also postpones its guide refresh. A guide-only sync still refreshes the guide. |

The foreground check is skipped in these cases:
- when no enabled Dispatcharr source exists;
- while another sync is running;
- while parental controls are in restricted mode.

Routine checks never show toasts. A failing server is logged once per failure streak.

---

## 4. Simultaneous streams (connection budget)

The source editor has a **Simultaneous streams** setting:

- **Auto (from Dispatcharr)** (default): Dialbird reads `TunerCount` from Dispatcharr's `/hdhr/discover.json`.
  - A `TunerCount` from **1 to 5** is used as the limit.
  - A count above 5 is treated as unknown, and Auto uses **2**. Dispatcharr computes `TunerCount` as the sum of `max_streams` over all active provider accounts, or `10 +` custom streams when an account is unlimited. It ignores the channel profile, so a large count is an aggregate rather than what one TV can actually use.
  - If `discover.json` cannot be read, Dialbird keeps the previous value, or uses 2.
- **1–5**: a manual limit. It is capped by a usable `TunerCount` of 1–5, so it can never exceed what Dispatcharr reports.

The budget is shared by live playback, Multi-View tiles and DVR recordings. Two Dialbird sources pointing at the same Dispatcharr server with the same user share a single budget.

---

## 5. Dispatcharr type vs. the HDHomeRun path

Dispatcharr also emulates an HDHomeRun tuner at `http://<server>:9191/hdhr`. You can add it as an **HDHomeRun OTA** source with the address `192.168.1.50:9191/hdhr`, because HDHomeRun sources accept `host[:port][/path]`.

The **Dispatcharr** source type is the better choice:

| | Dispatcharr source | HDHomeRun path (`host:9191/hdhr`) |
| :--- | :--- | :--- |
| Channel data | Numbers, names, **groups**, **logos**, order | Number, name and stream URL only (`lineup.json`) |
| Guide | Dispatcharr's EPG, matched automatically | None. You must add an Extra XMLTV EPG feed yourself. |
| Channel names and groups | Kept exactly as Dispatcharr publishes them | Processed by Dialbird's smart mapper like any other HDHomeRun source |
| Change pickup | Automatic (see section 3) | Only on a manual or scheduled refresh |
| Connection budget | `TunerCount`-based Auto mode | `TunerCount`, used as a physical tuner count |
| Remote / authenticated access | Supported with HTTPS and XC credentials | Private LAN only |

When an HDHomeRun address turns out to be a Dispatcharr server (its `discover.json` friendly name mentions Dispatcharr), the HDHomeRun editor offers **Use Dispatcharr** to switch.

---

## 6. Troubleshooting

| Message in Dialbird | Likely cause and fix |
| :--- | :--- |
| *Dispatcharr refused access. Check its Network Access settings.* (HTTP 403) | Dispatcharr's **Network Access** settings do not allow the TV's IP address for the **M3U / EPG** endpoints (`M3U_EPG`). In Dispatcharr, open Settings → Network Access and add your LAN range (for example `192.168.1.0/24`) to the M3U/EPG entry, or use XC credentials with a permitted user. |
| *Dispatcharr requires a valid XC username and password.* (HTTP 401) | The server requires authentication, or the credentials are wrong. Use a Dispatcharr user that has an XC password set, and enter both fields. |
| *Channel profile not found in Dispatcharr.* (HTTP 404) | The profile name does not match a Dispatcharr channel profile. It must be the exact profile name. Leave it blank to get all channels. |
| *Dispatcharr returned no channels.* | The profile or user has no enabled channels, or every stream URL pointed at a different host than the configured server (see below). |
| *This address does not look like a Dispatcharr server.* | The version endpoint did not return Dispatcharr's JSON, or the M3U was not a valid playlist. Check the port (`9191`) and any reverse-proxy path prefix. |
| *Could not reach the Dispatcharr server…* / *took too long to respond* | Wrong IP or port, the container is stopped, or a firewall or VPN is in the way. Make sure the TV and the server are on the same network. |
| *"Require HTTPS for credentialed requests" is on…* | **Settings → Require HTTPS for Credentialed Requests** is enabled and XC credentials would be sent over `http://`. Use an `https://` Dispatcharr address, remove the credentials (plain `http://` on the LAN without credentials is fine), or turn the setting off. |
| *Dialbird blocked this address because its name resolves to a private network address…* | A public-looking host name resolved to a LAN address. Dialbird blocks this to prevent DNS-rebinding attacks. Enter the server's LAN IP instead, for example `http://192.168.1.50:9191`. |

Other notes:

- **Streams on another host are skipped.** Dialbird accepts only stream URLs on the configured Dispatcharr host and port (ports 80 and 443 count as the same web origin). If Dispatcharr sits behind a reverse proxy, configure Dialbird with the same public URL that Dispatcharr writes into its M3U.
- **HTTPS behind a reverse proxy.** If you configure an `https://` base and Dispatcharr still emits `http://` stream URLs on the same host (for example because the proxy does not forward `X-Forwarded-Proto`), Dialbird upgrades them to `https://`. That way XC credentials in stream paths never travel in cleartext.
- **Plain HTTP outside the LAN.** The editor warns you when a non-LAN Dispatcharr address uses `http://`, because stream URLs (and credentials, if set) are readable on the network.
- **Backups and TV-to-TV clone.** Dialbird imports backup schemas `v1` through `v10`. Exports use `v10` for more than 25 sources. Smaller backups use `v9` for features such as favorite folders or recurring Auto-DVR rules, `v8` for Dispatcharr, and `v7` otherwise. Versions before 3.1.0 cannot import a Dispatcharr backup.
