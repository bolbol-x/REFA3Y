# REFA3Y (CloudStreamPC)

The app is called **CloudStreamPC** (folder, exe, `run.bat`); the website it serves is called **REFA3Y**.

A small **Windows desktop app** that turns your PC into a streaming hub for your home network.

* It runs **CloudStream-style JavaScript extensions** inside an embedded **QuickJS** engine.
* It serves a **web interface on port 8787**. Open it from any phone, tablet, TV or other PC on the same Wi-Fi to browse, search and play.
* It manages **repositories** (lists of extensions): downloads the `.js` files, loads them, runs them.

> This is **not** a port of the Android app (no Android UI). It runs JavaScript extensions, and — through an **experimental DEX bridge** — Android `.cs3` plugins too (see *Android plugins on the PC* below).

---

## 1. Requirements (Windows)

| You need | Notes |
|---|---|
| **JDK 17 or newer** | e.g. [Temurin 17](https://adoptium.net/temurin/releases/?version=17). Check with `java -version`. |
| Internet on first build | Gradle downloads its dependencies once. |
| Gradle | **Not required** – the included `gradlew.bat` wrapper downloads Gradle 8.7 for you. (If you have Gradle 8+, `gradle installDist` works too.) |

## 2. Run it

**Easiest:** double-click **`run.bat`**. First run builds the app (1–2 minutes), then starts it. Next runs start instantly. Use `run.bat rebuild` after changing the source.

**Manual:**

```bat
gradlew.bat installDist
build\install\CloudStreamPC\bin\CloudStreamPC.bat
```

On startup the console prints both addresses:

```
  On this PC:        http://localhost:8787
  On your network:   http://192.168.1.23:8787   <- open this on phones / TVs / tablets
```

A tray icon appears (bottom-right, maybe under the `^` arrow) with **Open CloudStreamPC**, **Open LAN address**, and **Exit** (clean shutdown).

**Change the port:** set `CSPC_PORT` first.

```bat
set CSPC_PORT=9000
run.bat
```

**Where data lives:** `%APPDATA%\CloudStreamPC` (database `cloudstreampc.db`, cached extension files). Override with the `CSPC_DATA` environment variable.

### Open it by name (`http://your_pcname.local:8787`)

CloudStreamPC announces a `.local` name on your network itself (mDNS), so you do not depend on Windows doing it. By default the name is your computer name (run `hostname` to see it); the address is shown on the Home banner and in **Settings**.

* **Pick your own name:** *Settings → Open CloudStreamPC on other devices → type a name → Use this name* (letters, numbers, dashes). It is saved and re-announced immediately. You can also start with `set CSPC_HOSTNAME=youssef`.
* If another device already owns the name, CloudStreamPC uses the next free one and tells you which.
* Works on Windows 10/11, iPhone/iPad, Mac and most Android phones. Some TVs and older devices can't look up `.local` names: use the IP address there.
* **Doesn't open?** Set the network profile to *Private*, allow Java through the firewall on Private networks (UDP 5353 is used for the lookup), or on the PC itself just use `http://localhost:8787`. For a guaranteed name on the PC itself add `127.0.0.1 your_pcname.local` to `C:\Windows\System32\drivers\etc\hosts` (Notepad as administrator).
* To drop the port too (`http://your_pcname.local`): `set CSPC_PORT=80` before `run.bat` (port 80 must be free).

### Windows Firewall (important for other devices)

The first time it runs, Windows asks whether to allow **Java** (“OpenJDK Platform binary”) through the firewall. Tick **Private networks** and click *Allow*. If you missed the prompt:

1. *Windows Security → Firewall & network protection → Allow an app through firewall*.
2. Find **OpenJDK Platform binary** (or *Java(TM) Platform SE binary*), tick **Private**.
3. Or add an inbound rule for **TCP 8787**.

Also make sure your Wi-Fi network profile is set to **Private** (Settings → Network & Internet → Wi-Fi → your network).

## 3. First five minutes

1. Run `run.bat`. Open `http://localhost:8787` on the PC.
2. **Home** already shows two built-in providers: **Demo** (open-license sample videos, an HLS test stream, an Arabic-named item, a 3-episode series) and **Internet Archive** (thousands of public-domain films, classic TV and cartoons, with search). Click any title → *Play*. This proves the whole pipeline works.
3. Open the **LAN address** shown at the top of Home on your phone (same Wi-Fi).
4. Go to **Repositories** → paste a JavaScript repository URL (`repo.json`) → *Add repository*. Its extensions appear under **Extensions**, enabled by default. Use the switch to disable any, *Reload* to restart one.
5. Use **Search** to query every enabled extension at once. Providers that fail are listed at the bottom instead of breaking the page.
6. **Settings** has a copyable LAN URL, firewall hints, an optional PIN, and *Route all streams through this PC*.

### About the default repositories

On first run these five are seeded, in this order:

1. `https://raw.githubusercontent.com/3rby22/3rby-repo/main/repo.json`
2. `https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/master/repo.json`
3. `https://raw.githubusercontent.com/Consu93/Cloudstream-Extensions/master/repo.json`
4. `https://raw.githubusercontent.com/hexated/cloudstream-extensions-hexated/master/repo.json`
5. `https://raw.githubusercontent.com/likdev256/cloudstream-extensions/master/repo.json`

**Heads-up (checked October 2026):** all five of these URLs currently return **HTTP 404** (the repos were renamed, moved or deleted). CloudStreamPC shows this as a red error on the *Repositories* page rather than crashing. The official CloudStream list now lives at
`https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json`; it contains Android `.cs3` plugins, which run through the DEX bridge (switched off by default — turn them on in *Extensions*). Remove dead entries with *Remove* and add working ones with *Add repository*. Out of the box you get the built-in **Demo** and **Internet Archive** providers. The official repository above is also added automatically (last in the list).

**“I added a repository and no movies show up”:** most public CloudStream repositories consist of `.cs3` plugins. They are added **switched off**: open *Extensions* and enable the ones you want. A plugin that needs Android-only features (WebView, Android screens, Cloudflare solving) shows a per-plugin error instead of results.

### Android plugins on the PC (experimental DEX bridge)

A `.cs3` is a zip with `classes.dex` (Android bytecode) and `manifest.json`. CloudStreamPC:

1. downloads it and converts the DEX to a normal JVM jar with **dex2jar** (cached in `<data>/cache/dex`),
2. loads it in its own class loader against the real **CloudStream JVM library** (`com.github.recloudstream.cloudstream:library-jvm`, from JitPack: `MainAPI`, `loadExtractor` and ~650 video extractors, NiceHttp…),
3. calls the plugin's `load()`, takes the registered `MainAPI` and adapts `getMainPage` / `search` / `load` / `loadLinks` to the same JSON the JavaScript extensions use, so the UI, proxy and player do not care which kind it is.

Every plugin call runs on its own thread with a timeout; a crashing, hanging or incompatible plugin only produces an error on its own row. Verified with the official plugins: **Internet Archive, Dailymotion, YouTube** (search, details, links and proxied playback). **Invidious** depends on public instances being up; **Twitch** returned nothing from this test network. Plugins that use the Android framework (`WebView`, `Context` services, resources) fail with “needs Android-only code…”. Plugin and library API versions can differ, which can also cause errors. The first request to a plugin takes a few seconds (download + conversion).


**Filters (All / Movies / TV Series / Anime / Arabic / Hindi):** they apply to every result one by one, on Home and Search, not just to whole extensions. Items are classified by their `type` (Movie, TvSeries, Anime, Cartoon...) and, for Arabic/Hindi, by the extension language, an item `lang`, or the script of the title. Extensions can also read the filter themselves: `getMainPage(page, filter)` and `search(query, page, filter)`.

**Continue watching:** the player remembers where you stopped (stored on the PC, so every device sees the same list). Home shows a *Continue watching* row at the top with a progress bar; click to resume. Finished videos disappear from the row; when an episode ends, the next one is queued as *Up next*. Remove an entry with the ✕ on its card.

**Error pop-up:** whenever something fails (a request to the server, an extension, the player, a script error), a dialog shows what failed, a hint, technical details and a **Copy report** button. A red 🐞 button in the bottom-right corner re-opens the list. The server-side log is in the console window.

---

## 4. Writing a JavaScript extension

An extension is one `.js` file that calls `cloudstream.registerExtension({...})` once. The full, working template is `src/main/resources/builtin/demo.provider.js`.

Each extension runs in **its own QuickJS engine on its own thread** with a hard time limit per call (60 s for load/links, 25 s for home/search fan-out). Methods may be plain functions, return Promises, or be `async`.

### Helpers available to your code

| Helper | Returns |
|---|---|
| `cloudstream.http(url, {method, headers, body \| data, json})` | `{code, ok, headers, body, json}` – **synchronous**, no `await` needed. `json:` auto-stringifies and sets `Content-Type`. `data:` object → form-encoded. |
| `cloudstream.http.get(url, opts)` / `.post(url, opts)` | same |
| `cloudstream.getJson(url, opts)` | parsed JSON; throws if the response isn't JSON |
| `cloudstream.parseHtml(html, baseUrl)` | Jsoup-backed document: `.select(css)` → `[{tag,text,html,attrs}]`, `.selectFirst(css)`, `.selectText(css)` → `string[]`, `.selectAttr(css, attr)` → `string[]` (`href`/`src` come back absolute). Returned elements have the same methods for nested queries. |
| `cloudstream.log(...)` | printed on the PC console, prefixed with the extension name |
| `cloudstream.sleep(ms)` | blocking sleep (max 5 s) |

`console.log`, `atob`, `btoa`, and a minimal `setTimeout` also exist.

### Methods you implement

| Method | Must return |
|---|---|
| `getMainPage()` (or a `mainPage` property) | `[{ title, items: [{name, url, type, poster, year}] }]`. Loose top-level items are grouped into a “More” section. |
| `search(query, page, filter)` | `[{name, url, type, poster, year, lang}]` (`type`: Movie, TvSeries, Anime, Cartoon...; `lang` optional, e.g. `ar`) |
| `load(url)` | `{title, description, poster, year, type, episodes: [{name, data, episode, season, poster}]}`. A movie is a single episode (or omit `episodes` and it is built for you). |
| `loadLinks(data)` | `[{url, quality, headers: {Referer: "..."}, proxy: true}]` (`headers` and `proxy` are optional; `proxy: true` always routes this link through the PC, which fixes hotlink/CORS problems) |

Field names are forgiving: `title`/`name`, `url`/`link`, `poster`/`posterUrl`/`image`, `plot`/`description`. `data` can be a string or any JSON value – it is handed back to `loadLinks` unchanged.

### Full example

```js
const BASE = 'https://example.com';

cloudstream.registerExtension({
  name: 'Example Site',
  internalName: 'examplesite',
  language: 'en',                       // 'ar' → shows under the Arabic filter, 'hi' → Hindi
  types: ['Movie', 'TvSeries'],         // 'Anime' → Anime filter, 'Movie' → Movies, 'TvSeries' → TV
  tvTypes: ['Movie', 'TvSeries'],
  description: 'Scrapes example.com',

  async getMainPage() {
    const r = cloudstream.http.get(BASE + '/');
    const doc = cloudstream.parseHtml(r.body, BASE + '/');
    const items = doc.select('.card').map(c => ({
      name: c.selectFirst('h3').text,
      url: c.selectFirst('a').attrs.href,          // already absolute
      poster: c.selectAttr('img', 'src')[0],
    }));
    return [{ title: 'Latest', items }];
  },

  async search(query, page) {
    const j = cloudstream.getJson(BASE + '/api/search?q=' + encodeURIComponent(query) + '&p=' + page);
    return j.results.map(x => ({ name: x.title, url: BASE + '/title/' + x.id, poster: x.img, year: x.year }));
  },

  async load(url) {
    const doc = cloudstream.parseHtml(cloudstream.http(url).body, url);
    return {
      title: doc.selectFirst('h1').text,
      description: doc.selectFirst('.plot')?.text,
      poster: doc.selectAttr('.poster img', 'src')[0],
      type: 'TvSeries',
      episodes: doc.select('.ep').map((e, i) => ({
        name: e.text, episode: i + 1, season: 1,
        data: { page: e.attrs['data-href'] },       // objects are fine
      })),
    };
  },

  async loadLinks(data) {
    const page = cloudstream.http(data.page, { headers: { Referer: BASE } });
    const m3u8 = /"file":"([^"]+\.m3u8[^"]*)"/.exec(page.body);
    if (!m3u8) return [];
    return [{ url: m3u8[1].replace(/\\\//g, '/'), quality: 'Auto', headers: { Referer: BASE } }];
  },
});
```

A tiny runnable scraper repo with deliberately broken extensions (to see error handling) is in `examples/test-repo/`:

```bat
cd examples\test-repo
python -m http.server 9099 --bind 127.0.0.1
```
then add `http://localhost:9099/repo.json` in *Repositories*.

## 5. Repository formats accepted

* **`repo.json`** with `pluginLists`: an array of URLs, each is fetched (array or object):
  `{"name":"My repo","manifestVersion":1,"pluginLists":["https://…/plugins.json"]}`
* **`extensions.json` / `index.json` style**: an object with an `extensions` (or `plugins`) array.
* **A bare JSON array** of entries.

Entry fields: `name`, `internalName`, `url` (also `fileUrl` / `downloadUrl`; relative URLs are resolved against the repo), `language` (default `en`), `types`, `tvTypes`, `iconUrl`, `description`, `version`.
An entry is **runnable** if its URL ends in `.js` (JavaScript) or `.cs3` (Android plugin via the DEX bridge, disabled by default); anything else (e.g. `.apk`) is stored and shown as *Not supported*.

On refresh a repo's entries are replaced, but extensions **you disabled stay disabled**. Disabling a repo disables its JS extensions; removing a repo deletes its extensions.

## 6. How the stream proxy works

`GET /api/proxy?url=<link>&h=<base64 JSON headers>`

* Forwards your headers (e.g. `Referer`), adds a normal browser `User-Agent` if none was given, forwards the player's `Range` header and returns `Accept-Ranges`/`Content-Range`, so **seeking works**. Bytes are **streamed**, never fully buffered.
* **HLS (`.m3u8`)** playlists are rewritten: every segment line and every `URI="…"` (variants, keys, subtitles) is made absolute and routed back through the proxy with the same headers. The whole chain works from any LAN device, without CORS problems.
* A link is routed through the proxy when it **carries headers**, is **`.m3u8`**, is marked **`proxy: true`** by the extension, or when *“Route all streams through this PC”* is on. Otherwise the browser gets the direct URL.
* The proxy endpoint is exempt from the PIN (a `<video>` tag can't send headers).

## 7. Optional PIN

*Settings → PIN*. Stored as SHA-256. When set, every `/api/*` route needs the PIN (header `X-PIN` or `?pin=`) except `/api/status`, `/api/pin-check` and `/api/proxy`. The web UI asks once per browser session and retries automatically.
It is a convenience lock for your home network, **not** strong security – the connection is plain HTTP.

## 8. API quick reference

All endpoints return JSON. Errors look like `{"ok":false,"error":"…"}`.

| | |
|---|---|
| `GET /api/status` | version, ip, port, `lanUrl`, `pinRequired`, repo count, extension counts |
| `GET /api/filters` | `all, movies, tv, anime, arabic, hindi` |
| `GET /api/home?filter=` | `providers: [{provider, internalName, language, sections}` or `{…, error}]`, cached ~5 min (`&refresh=1` to bypass) |
| `GET /api/search?q=&filter=&page=` | one entry per provider with `items` (and `error` if it failed) |
| `GET /api/load?ext=&url=` | normalized details + episodes |
| `GET /api/links?ext=&data=&title=&poster=` | links, proxy-wrapped when needed |
| `GET /api/proxy?url=&h=` | the stream proxy |
| `GET /api/extensions`, `POST …/toggle {id,enabled}`, `…/reload {id}`, `…/reload-all` | extension admin |
| `GET /api/repos`, `POST …/add {url}`, `…/refresh {id?}`, `…/toggle {id,enabled}`, `…/remove {id}` | repository admin |
| `GET /api/history?limit=`, `POST /api/history/clear` | history (last ~500) |
| `GET /api/progress`, `GET /api/progress/get?ext=&url=&data=`, `POST /api/progress`, `POST /api/progress/remove {key}` | Continue watching |
| `GET /api/watchlater`, `POST …/add {key,title,poster,kind,payload}`, `POST …/remove {key}` | Watch later list |
| `POST /api/settings/hostname {name}` | choose the `<name>.local` address |
| `GET /api/settings`, `POST …/pin {pin}`, `…/proxy-all {proxyAll}` | settings |

## REFA3Y interface

* **Layout** inspired by modern streaming apps: slim icon sidebar (Search, Home, Movies, TV Shows, Collections, Watch later, Surprise me; Extensions / Repositories / History / Settings at the bottom; a bottom tab bar on phones), a rotating hero banner on Home, big posters in scroll rows with ‹ › arrows.  Files: `css/theme.css` (look + animations), `js/ui.js` (hero, rows, collections, watch later), `js/app.js` (pages), `index.html` (logo symbol, splash, sidebar).
* **Name and logo**: the site name is set in `index.html` (title, logo) and `SITE` in `js/app.js`.  The red ribbon "R" is an inline SVG (`#refa-mark`); the intro animation plays once per browser session (skipped when the OS asks for reduced motion; click to skip).
* **Animations and blur**: page transitions, hero cross-fade, card hover zoom, poster fade-in, frosted-glass sidebar, header, dialogs and toasts.
* **Watch later**: the **+** on any poster (or the button on a title page) saves it on the PC (`watch_later` table), so every device sees the same list (`#/watchlater`).
* **Marvel · DC · Disney · Cartoons**: four tiles on Home (and `#/collections`).  Each opens a page with every English-language title of that brand, grouped by franchise and sorted by release year.  The lists are curated in `tools/catalog_lists.py`; `python3 tools/build_catalog.py` looks the posters up on Wikipedia and writes `src/main/resources/web/data/catalog.json` (re-run it to refresh; only released titles are included).  Tapping a title searches your enabled extensions and opens the best match; if none of them has it you get a "not found on your sources" page.
* **Sorting**: episodes are always shown season by season, episode 1 first (even if the source lists them newest-first); search results are ordered by relevance; Search, Movies and TV Shows pages have *Best match / A–Z / Newest* sort buttons.
* **No Arabic on screen**: Arabic text is hidden until it has been translated; if translation is unavailable it is transliterated into Latin letters locally.

## Browsing like a normal streaming app

* **One card per title.** Results from all extensions are merged: "The Mentalist Season 1 … Season 7" (and the same show from other extensions) become one card called *The Mentalist* with the newest season's poster.  Opening it shows season tabs; each season loads on demand and falls back to another extension if one fails.  Movies that several extensions list are merged the same way (different years stay separate).  Extension names are no longer shown anywhere in browsing.  (`js/grouping.js`)
* **Progress on every episode** in an episode list (bar, "12:30 left", "✓ Watched", Resume/Replay).  Stored per episode on the PC (`/api/progress/episodes`), so all your devices agree.
* **Back button** goes to the page you came from (episode → episode list → search/home), never back into a copy of the same page.
* **English everywhere.** Arabic titles, descriptions, row names and episode names are translated to English automatically (`POST /api/translate`; Google's public dictionary endpoint with MyMemory as fallback; results are cached in `<data>/cache/translate.json`).  Needs internet on the PC; turn it off in Settings → Language.  Subtitle files are never translated.
* Failing extensions no longer pop up the debug dialog while browsing; they are listed behind the 🐞 button.

## The video player

Playing anything opens a Netflix-style player (`js/player.js`, `css/player.css`):

* **Controls** hide after 3 s, with a big play button, ±10 s skip, a seek bar with buffered range and hover time, speed, source/quality menu, Picture-in-Picture, fullscreen, "up next" card and auto-play of the next episode.
* **Keyboard**: Space/K play, J/L or ←/→ ∓10 s, ↑/↓ volume, M mute, F fullscreen, C captions, N next episode, `<` `>` speed, 0-9 jump, Z/X caption delay.  Mouse: double-click = fullscreen, wheel over the volume = volume.  Touch: tap to show controls, double-tap left/right = ∓10 s, double-tap middle = fullscreen.
* **Volume boost up to 300 %** (orange part of the slider; also in Settings ⚙).  It uses the browser's audio engine, which needs a same-origin video, so the first time you go over 100 % a direct link is silently re-routed through the PC relay (same position, same video).  Volume and boost are remembered.
* **Captions (CC button)**: *English* and *Arabic* are at the top.  Order of preference: the caption the extension itself supplies, then the best match on OpenSubtitles (found by title, year, season and episode; Arabic files in Windows-1256 are converted to proper text).  You can also edit the search title, pick another release, load a local `.srt`/`.vtt`, or use tracks embedded in an HLS stream.  Size, style, colour and delay are adjustable; Arabic is rendered right-to-left.  Your language choice is remembered and applied automatically next time.
* Endpoints: `GET /api/subtitles/search?q=&year=&season=&episode=&langs=en,ar` and `GET /api/subtitles/file?url=&enc=&lang=` (returns WebVTT).  `/api/links` now also returns `subtitles:[{lang,url}]` when a `.cs3` plugin or JS extension supplies captions (JS: return `{links:[...], subtitles:[{lang,url}]}`).
* Online subtitle search needs internet access to `rest.opensubtitles.org` / `dl.opensubtitles.org`; if that site is down the CC menu says so and local files still work.

## 9. Troubleshooting

**Other devices can't open the address**
* Windows Firewall – allow Java on **Private** networks (see above), or open TCP 8787.
* Same Wi-Fi/router? **Guest networks** and some routers isolate devices (“AP/client isolation”). Use the main network.
* Wrong IP shown (VPN / virtual adapter)? Run `ipconfig`, take the IPv4 of your Wi-Fi/Ethernet adapter and use `http://<that-ip>:8787`.
* Port in use → set `CSPC_PORT` to another number.

**mDNS caveat:** `http://<pcname>.local:8787` relies on mDNS support in the device you browse from (works on Windows 10/11, macOS, iOS and most Android). CloudStreamPC also advertises itself as `CloudStreamPC` (`_http._tcp`) on a best-effort basis. Corporate/guest networks and some TVs block or lack mDNS. **Typing the IP always works.**

**A video won't play on my TV/phone:** switch on *Route all streams through this PC* in Settings (fixes CORS / mixed http-https / header-protected links). `.mpd` (DASH) isn't supported by the built-in player.

**An extension shows an error:** the message is shown next to its name on Home/Search. *Extensions → Reload* restarts its engine. One failing extension never affects the others; a call that runs too long is cancelled.

**“No extensions are switched on”:** enable some on *Extensions*; the built-in Demo can be switched back on there.

**QuickJS binding version note:** the spec suggested `wang.harlon.quickjs:wrapper-java`. At the time of writing that artifact ships **no desktop native libraries** (only Android), so it can't run on a Windows JVM. CloudStreamPC uses **`io.github.dokar3:quickjs-kt-jvm`**, which bundles `windows_x64`, `linux`, and `macOS` natives. Every QuickJS call lives in **one file, `ext/JsEngine.kt`**, so swapping bindings means editing that file only. Differences you may notice: this binding drains pending promise jobs itself (extension code just uses `await`), so there is no separate “microtask pump” in `runtime.js`. It needs a recent Kotlin compiler (the project uses Kotlin 2.4).

**Build problems:** `java -version` must say 17+. Delete the `build` folder and run `run.bat rebuild`.

## 10. Legal note

CloudStreamPC is a generic player/runner. **It hosts, stores and distributes no content**, and ships with no sources other than a few open-license demo videos (Blender Foundation, CC-BY; Apple's public HLS test stream). Extensions and repositories are third-party code you choose to add; you are responsible for what they access and for complying with the laws and terms of service that apply to you. Only use sources you are legally allowed to use.

---

### Project layout

```
src/main/kotlin/com/cloudstreampc/
  Main.kt                 startup / shutdown
  util/Utils.kt           json, sha256, data dir, tolerant JSON accessors
  net/Net.kt              shared HTTP clients, LAN IP detect, mDNS
  db/Db.kt                SQLite (WAL) + Exposed tables
  model/Models.kt         DTOs
  ext/JsEngine.kt         ONLY file touching the QuickJS binding
  ext/HtmlBridge.kt       Jsoup doc store (LRU)
  ext/ExtensionRuntime.kt one engine per extension, bridges, timeouts
  ext/Parsing.kt          normalise extension output
  ext/ExtensionManager.kt runtimes, filters, parallel fan-out
  repo/RepositoryManager.kt  seeding, fetching, parsing, refresh
  server/Server.kt        Ktor routes, PIN guard, static UI
  server/Proxy.kt         stream proxy + m3u8 rewriting
  tray/Tray.kt            system tray
src/main/resources/       logback.xml, ext/runtime.js, builtin/demo.provider.js, web/ (UI + hls.js)
```

## Compatibility mode (MKV / HEVC / Dolby / DTS)

Browsers can't play MKV files, most HEVC (x265) video, or Dolby Digital / DTS sound (symptoms: "format not supported", black
screen, or video without sound). The player switches to **compatibility mode** automatically (or via the player's settings
menu, *Compatibility mode*): the PC converts the stream while you watch to H.264 + AAC with ffmpeg and serves it as HLS.

* ffmpeg ships inside the app (Windows build) and is unpacked once into `%APPDATA%\CloudStreamPC\ffmpeg` at startup - nothing is downloaded. On Linux/macOS an ffmpeg on `PATH` is used.
* Quality (480p / 720p / 1080p) is chosen in the same menu. Converting uses CPU; 4K HEVC sources need a fast PC.
* Converted segments are cached for 12 hours in the data folder (`cache/tc`).
* API: `GET /api/transcode/status`, `POST /api/transcode/install`, `GET /api/transcode/playlist.m3u8?url&h&q`, `GET /api/transcode/seg?url&h&q&n`.


## Title pages, servers and sources (round 14)

* **One card per movie / show.** Search folds every extension's copy of a title into one Cinemeta entry (clean name, poster, year). Opening it shows the **title page**: backdrop, poster, rating, genres, Play / Watch later / Trailer, overview, top cast, season cards and episode cards with pictures and progress.
* **SERVER SOURCE chips.** Every enabled extension that has the title (found by searching them all - e.g. *UHD Movies* and *Akwam* for the same film), plus the embed servers (VidLink Pro, VidSrc.sh, MultiEmbed, AutoEmbed, VidSrc.to, 2Embed) and your Stremio addons. Pick one and press Play; switch servers any time from the **Servers** button in the player (the same episode, your place is kept). Embed servers play inside their own page and may show ads.
* **Defaults.** First start adds the `phisher98/cloudstream-extensions-phisher` and `Abodabodd/re-3arabi` repositories and switches on `UHDmoviesProvider` and `Akwam` once.
* **+ Add Repo** (Extensions and Repositories pages) accepts a CloudStream repository link *or* a Stremio addon link (`.../manifest.json`). Torrentio and MediaFusion are pre-added; they only return playable streams when configured with a debrid service on their own website - paste that configured link here.
* Metadata comes from Cinemeta (`v3-cinemeta.strem.io`, no key). Development tip: `CSPC_WEB=<path to src/main/resources/web>` serves the web folder from disk without rebuilding.

## My Library, video cache, cast photos (round 15)

* **My Library** (folder icon in the side bar) - **+ Add media** opens a folder chooser for the PC that runs REFA3Y. Videos are recognised by file name (`Inception (2010).mkv`, `Show Name S01E02.mp4`), get posters from Cinemeta and open on the normal title page with a **My Library** server. Every device on your network can play them. Folders can only be added on the PC itself.
* **Video cache** (Settings): saves a copy of what you play, finishes the download in the background when nothing is playing, and plays it instantly (and offline) next time, even from another provider's link. Limits 10 / 25 / 50 / 100 GB or no limit (least recently used videos are removed first), choose-folder button, list with Play / Delete / Clear.
* Actor photos come from IMDb's public search suggestions (`/api/people`).

## Round 16 - embed servers play natively, and REFA3Y speaks Jellyfin

### Embed servers in REFA3Y's own player
VidLink Pro, VidSrc.sh, VidSrc.to, MultiEmbed, AutoEmbed and 2Embed Streamer used to open in ad-filled iframes. Now REFA3Y
(`media/BrowserSniffer.kt`, `sources/Embeds.kt`) opens the server in a hidden copy of Edge/Chrome (DevTools protocol; pop-ups
closed, ads/images/fonts blocked), "presses play" like a viewer, and records the real HLS/MP4 stream the page requests
(detected by content, so `/_stream?id=...` URLs work). That stream plays in the normal player (progress, next episode, seek).
Short adverts are rejected by measuring the playlist length. Some hosts hide TS segments behind a fake PNG header; the proxy
strips it. If nothing can be extracted the old embedded page is shown as a fallback.
Needs Microsoft Edge or Google Chrome on the PC (`CSPC_BROWSER` overrides the path). `GET /api/links?ext=embed:<id>&data=<tv|movie>|<imdb>|<tmdb>|<s>|<e>`.

### Jellyfin server mode
The Jellyfin apps (LG webOS, Android TV, Fire TV, phones) can connect to REFA3Y: port **8096** (`CSPC_JF_PORT`; also works on
the main port), UDP discovery on 7359, user `REFA3Y` (password = PIN if set). Libraries: My Library Movies/Shows and REFA3Y
Movies/TV Shows (Cinemeta catalogue). Library files play directly (H.264/AAC MP4) or through the converter (HLS); catalogue titles are
found live through the embed servers. Resume position is kept per item (`jf-state.json`). Settings -> "Jellyfin" shows the address.

### Round 16b - player and Jellyfin polish
- Player shows "Finding the stream on <server>… N s" while an embed server is asked; if a server has nothing, the next one is tried automatically (last good server first, max 4, then the server's own page).
- HLS timeouts relaxed for slow hosts. Jellyfin: tested against the real jellyfin-web client (login, browse, search, details, resume, playback); paths are matched case-insensitively.

## Round 17

- **Akwam** — its old domain `ak.sv` no longer exists. `Net.httpSync` and the CloudStream-library HTTP client (`DexMirrors` in `dex/DexRuntime.kt`) now retry a dead domain on its mirrors (`akwam.ss`, `akwam.com.co`, `akwam.net`) and remember the one that works. Add other moved sites to `Net.MIRRORS`.
- **Jellyfin diagnostics** — Settings → Jellyfin lists every LAN address of this PC (the right one depends on which network the TV is on), shows live requests received from Jellyfin apps (so you can see whether the TV reaches the PC at all), reports a port-8096 bind failure and whether Edge/Chrome was found. UDP discovery now answers with the PC's address on the asker's own subnet. Addresses are also printed in the console at startup.
- **Player look** — glass control panels, softer gradients, glowing red seek bar with a hover time chip, round hover buttons, big glass play disc, rounded cinematic frame (`css/player.css`, last section).

- **"Connection cannot be established" on the TV** — this is a network-level failure (the TV never reached the PC). Jellyfin is served on both port 8787 (same as the web UI) and 8096. Try `http://<PC-IP>:8787` on the TV first; if the web UI opens from your phone, that port is already allowed through the firewall. For port 8096 run in an Administrator Command Prompt: `netsh advfirewall firewall add rule name="REFA3Y Jellyfin" dir=in action=allow protocol=TCP localport=8096,8787 profile=private,public` and `netsh advfirewall firewall add rule name="REFA3Y Jellyfin discovery" dir=in action=allow protocol=UDP localport=7359`.
- **404 from server** — Jellyfin routes now also accept a trailing slash and `/jellyfin` / `/emby` base paths; a minimal `/socket` WebSocket answers keep-alives (adds `ktor-server-websockets`); anything that still 404s is listed as `NOT FOUND (404): …` in Settings → Jellyfin.
- **Timeouts** — finding a catalogue stream takes 10–60 s, longer than TV apps wait. Opening a title's page now starts the search in the background (Play is then instant); `PlaybackInfo` waits at most 10 s and then answers anyway (the playlist request waits for the stream); the two likeliest embed servers are tried in parallel.
- **Slow/timeouts from phones and TVs** — Ktor's `remoteHost` does a reverse-DNS lookup of the client on every request, which can stall for seconds on a Windows LAN. All request code now uses `remoteAddress` (plain IP, no lookup).
- **404 after discovery** — Jellyfin apps read any 404 on an endpoint we do not implement (e.g. `/Library/VirtualFolders`, `/Plugins`, `/System/Configuration`, `/Genres`) as "not a Jellyfin server". Unknown Jellyfin-style GETs now get an empty `{}` / `[]` answer (POST: 204), and every one is listed in Settings → Jellyfin as "not implemented, answered empty: …" so missing features can be added. (Implemented in `Jellyfin.unmatched`, called from the 404 handler in `Server.kt`.)
- **`/web/` — the Jellyfin web client** — the LG webOS (and Samsung/browser) Jellyfin apps do not talk to the server directly: after you add the server they open `<server>/web/index.html` (that is the `GET /web/manifest.json` seen in the log) and run the server's own web client. REFA3Y now bundles jellyfin-web 12.4 (`src/main/resources/jellyfin-web.zip`, GPL-2.0, from the official `jellyfin-web` Debian package) and unpacks it once into `<data>/jellyfin-web/` at startup (about 60 MB, first start only). Open `http://<PC-IP>:8096/web/` in any browser to use it directly.

## Jellyfin ↔ REFA3Y: one watch history, saved videos, your own files (follow-up 11)

- **Watch progress is shared.** What a Jellyfin app (Android, TV, web) reports is written into REFA3Y's own progress
  database (and the *Continue watching* row on the REFA3Y home page, which opens the title page). What you watch in
  REFA3Y shows up in Jellyfin's *Continue Watching*, resume position, and watched ticks. The newest side wins.
  Library items with an IMDb match share the same record as the catalogue title.
- **Next Up** now works (the episode after the last one you finished). **Favourites** are saved and listed.
- **Saved (cached) videos are part of My Library.** Finished downloads in the cache (Akwam, UHD Movies…) are scanned
  into the library under their real names, so Jellyfin and other devices can play them directly.
- **Your own files get pictures.** Library items with no artwork online get a frame of the video (needs ffmpeg) or a
  title card, instead of a blank tile.

## Marvel / DC / Disney / Cartoons in Jellyfin + a new player look (follow-up 12)

- **Jellyfin home now has four more tiles: Marvel, DC, Disney, Cartoons.** They use the same catalogue and franchise order
  as the tiles on the REFA3Y home page (`web/data/catalog.json`). Each tile holds franchise boxes (Iron Man, Thor, Star
  Wars, Shrek…); open one to see its movies/shows and play. Titles are matched once to IMDb (remembered in
  `jf-collections.json`), so they play through the same sources as everything else.
- **Fixed: every details page in the Jellyfin web/TV app crashed** ("w.find is not a function") because `/Items/<id>/Ancestors`
  answered `{}` instead of `[]`. `/Items/<id>/ThemeMedia` now has the shape the client expects too.
- **New player look** (Prime/Netflix style instead of YouTube): back arrow + show name over episode name at the top, a
  centred ⟲10 / play-pause / ⟳10 cluster, elapsed time on the left and remaining time on the right of a white seek bar,
  and a quiet icon row (volume · next · captions · settings · PiP · fullscreen) underneath.

## Round 19

- **Cache fixed.** Progressive MP4s were already cached; HLS streams (most providers) never were and entries had no title. The player now sends the title/season/episode/poster with the link request, the server tags the proxied link, and once playback stops `MediaCache` saves HLS to an MP4 with ffmpeg (through the local proxy). Saved files are reused by every provider and play offline.
- **Watched** replaces *Random* in the left menu (`#/watched`): every cached video with poster, S/E, size, saving progress, play and delete.
- **Marvel / DC / Disney / Cartoon** lists extended (Loki, WandaVision, Hawkeye, Moon Knight, Ms. Marvel, …); the same lists appear in the Jellyfin view.
- **IMDb rating** badge with votes on every title page.
- **Actor photos** come from IMDb (suggestion API + GraphQL, with Wikidata/Cinemeta fallback). The old bug was an inline `background:` shorthand that reset the image size; fixed in CSS.
- **Actor page** (`#/person?id=nm…`): bio, all movies and TV shows, each opening its title page.

## Round 20

- **Jellyfin: pick the source.** Every movie/episode in the Jellyfin apps now has a *Version* list: Auto, the extensions that have the title (Akwam, Aflaam, EgyWatch, UHD Movies…), the embed servers (VidLink, VidSrc, …) and Stremio addons. Choose one and that server is used. The extension search runs in the background (about 30 s the first time, cached 30 min), so open the title page, wait a moment, and the list fills in.
- **Jellyfin on Android: "connection cannot be established".** The server answers correctly on both ports. The usual causes are the Windows firewall and the way the address is typed. In *Library → Jellyfin* there is now a button **“Allow phones & TVs through the Windows firewall”** (one UAC prompt, opens TCP 8787, 8096 and UDP 7359). Use `http://<PC IP>:8096` (or `:8787`), not a `.local` name; both devices need the same Wi-Fi without guest/AP isolation. If the app is given a PC name, the server now hands back the PC's IP as its `LocalAddress`.
- **New Home.** Tabs *Home · Movies · TV Shows · Anime · Arabic* replace the per-extension rows. *Recently added* lists every 2026 movie (`#/recent`), plus new TV, popular and top-rated rows; the *Anime* tab uses AniList lists; the *Arabic* tab gathers the home sections of all Arabic providers into Ramadan / Recently added / Turkish / Asian / Arabic series / movies…
- **3rabi built in.** `src/main/resources/3rabi/` holds the 43 plugins of `Abodabodd/re-3arabi`; they are installed on first start (also if GitHub is unreachable) and the working Arabic/anime ones are switched on automatically.
- New endpoints: `/api/groups`, `/api/catalog`, `/api/recent`, `/api/anime`, `/api/home?only=`, `/api/jellyfin/firewall`.

### Round 20b: "Could not save – Error opening output files: Invalid argument"
Saving a streamed (HLS) video now starts ffmpeg *inside* the cache folder with a plain file name and no `-progress pipe:` output; a cache path with non-English letters (e.g. a Windows user name) or a refused progress pipe both end in that ffmpeg error. Progress is read from ffmpeg's normal status line. A failed save now also shows the line before ffmpeg's error.

### Round 20c: Jellyfin versions that "cannot be found", and subtitles
- Jellyfin apps ask for a picked version as if it were an item of its own (`/Items/<id>_x-Akwam`, `/Users/…/Items/<id>_x-Akwam`, `/Items/<id>_x-Akwam/PlaybackInfo`). That gave 404 and the app said the media was not found. Version ids are now understood everywhere (`baseId`), and a version request answers with that one version. Verified with the bundled jellyfin-web: choose Akwam → details → PlaybackInfo → playlist → stream resolved.
- **Subtitles in Jellyfin** use the same engine as the REFA3Y player: OpenSubtitles in English and Arabic (up to 3 each) plus any subtitle files the chosen source brings (“… (from source)”). They appear as external subtitle tracks (`/Videos/<id>/<version>/Subtitles/<n>/0/Stream.vtt`), always converted to WebVTT in UTF-8 (any encoding, zip/gzip, SRT).

### Round 20d: saving streamed videos – more robust
ffmpeg is now tried up to five ways: (1) copy, (2) copy the picture and re-encode the sound to AAC, (3)–(4) the same writing into the system temp folder first (synced/network cache folders can refuse how an mp4 is written), (5) re-encode everything. Only the first video and first audio stream are taken (no data/subtitle/cover streams). ffmpeg is told not to be picky about segment file names (the proxied segment URLs have no `.ts`), which previously made it refuse some HLS streams. A failed save shows ffmpeg's own error lines in the card and in the console window (`cache - ffmpeg (...) failed ...`).

### Round 20e: slow sources, automatic server fallback
- The Arabic/anime providers that sit behind a browser check or never answer (Faselhd, MyCima, Cinemana, Shahid4u, …) are no longer switched on automatically (existing installs get them switched off once). They stay installed; switch them on by hand in Extensions.
- A source that times out is skipped for 5 minutes in search/home, so one dead site no longer holds every search for 25 s.
- Play on a title page now tries the next servers by itself (up to 3 more) when the chosen one cannot give a stream.

## Android app (REFA3Y on your phone) — v1.0 / v1.1 (native)

`android/` builds an APK (Android 10+, minSdk 29) that **hosts REFA3Y from the phone**. It reuses the PC server code (`src/main/kotlin`) unchanged
except for a few small platform switches (`util/Platform.kt`, `Boot.kt`, `Gfx`, `DexLoader`, `BrowserSniffer`); the Android versions of those live in
`android/app/src/main/java/com/cloudstreampc/…`.

* **Server tab** – start/stop, the addresses other devices type (`http://<phone IP>:8787`, Jellyfin apps `http://<phone IP>:8096`), battery / storage permission buttons, "Share error log".
* **Native screens (v1.1, no WebView)** – Home (Recently added · 2026 movies, New TV, Popular, Trending anime, Top rated; tabs Movies / TV Shows / Anime / Arabic), Search (movie databases + every extension), My stuff (Continue watching, Watch later, History), Sources (Repositories with add/refresh/toggle/remove, Extensions with search + on/off, Stremio addons), title pages with server picker + seasons/episodes, and a Media3/ExoPlayer player (subtitles from OpenSubtitles + the source, resume, next episode). They talk to the in-app server on `127.0.0.1:8787`; two helper routes were added for them: `/api/native/sources` and `/api/native/resolve` (same engine as the Jellyfin source picker). The web UI is still served to other devices.
* PIN: the Server tab has **Set/Change PIN** and **Remove PIN**. The phone that hosts REFA3Y may always change or remove the PIN (even a forgotten one) because those requests come from the phone itself; other devices still need the PIN.
* v1.1 fix: `Unresolved class: class [B` (every call that read a response body with `body<ByteArray>()` failed on Android because kotlin-reflect cannot resolve `[B`); `Net.readAll` reads the channel instead.
* A **foreground service** (own process `:server`) keeps the server alive with the screen off (wake lock + Wi-Fi lock + multicast lock, restarts itself, optional start on boot).
* In v1: web UI, search, extensions incl. the 43 bundled 3rabi `.cs3` plugins (loaded straight through Android's `DexClassLoader`), title pages, player, Jellyfin server, subtitles.
* Not in v1 (PC only for now): HLS→MP4 cache / ffmpeg conversion, "embed servers" that need a desktop browser (VidLink, VidSrc…), "choose folder" dialog.

Build: `cd android && gradle :app:assembleDebug` (JDK 17, Android SDK 34 in `ANDROID_HOME`; needs ~1 GB RAM for Gradle). Output: `android/app/build/outputs/apk/debug/app-debug.apk`.
Data lives in the app's private folder (`files/data`), logs in `files/logs/refa3y.log`.

## Jellyfin clients (Litefin, Findroid, Swiftfin, jellyfin-web…) — compatibility pass

`tools/jf_conformance.py [http://host:8096]` acts like a Jellyfin client (header variants, home-screen burst, details page, PlaybackInfo, progress reports…) and flags wrong status codes, wrong JSON shapes and slow answers. Fixes made after checking Litefin's API calls:

- `/Items/Filters` and `/Items/Filters2` now return the real filter objects (`Genres`, `Tags`, `OfficialRatings`, `Years`, languages) instead of an item list – Litefin's filter menu read `.Genres` from them.
- `/Search/Hints` returns `{SearchHints:[…]}` (was an item list).
- `/Items/Thumbnails`, `/Shows/Upcoming`, `/LiveTv/*`: empty but correctly shaped lists. `/Localization/Cultures|Countries` are arrays. `/Items/{id}/Images`, `/Intros`, `/Videos/{id}/AdditionalParts` and `POST /ClientLog/Document` answer properly (AdditionalParts used to be treated as a video file).
- Unknown Jellyfin paths now answer with the right *shape* (`[]`, `{Items:[]…}`, `{SearchHints:[]}`) instead of `{}`.
- The details page no longer waits for the source probe (was 4–8 s, a TV app timeout): it waits ≤2.5 s, the probe finishes in the background.
- Franchise boxes (Marvel/DC/Disney/Cartoons) are warmed 15 s after start (first open took 5–7 s).
- `MediaSources[].Path` added.
- Litefin's optional companion plugin (`/Litefin/*`) is not provided; the 404 makes Litefin use the normal Jellyfin routes.

### Jellyfin: faster, more reliable playback (Play button)

What was slow / failing, and what changed (`tools/jf_playtest.py` times PlaybackInfo → first video bytes):

- **Everything is tried at the same time.** Before, the hidden-browser servers (VidLink, 2Embed…) ran first, one after another (up to 130 s), and only then the extensions. Now extensions (each hit is tried the moment the search finds it), Stremio addons and the browser servers race; the first one that *works* wins and the rest are cancelled. The browser starts 3 s later, so when an extension already has the title no browser is started at all.
- **A link is checked before it is handed to the TV** (playlist starts with `#EXTM3U` / the file answers with video bytes, not an error page). A dead link no longer reaches the player; the next server is used. Extensions try up to 4 links each.
- **If a link dies while starting playback, REFA3Y drops it and takes the next working server once** instead of failing.
- **mp4 links play directly** (no ffmpeg transcode) when the TV can decode them: before, every non-HLS link went through an HLS transcode (slow start, heavy CPU, "converter not ready" errors). mkv/avi/HEVC/AC3 still go through ffmpeg.
- **Cancelled searches really stop**: losing hidden-browser runs are interrupted (they used to keep running and pile up Chrome tabs until the PC ran out of memory).
- All switched-on extensions are loaded in the background at start (first Play after a start was "cold": 15-40 s).
- Browsing no longer starts a stream search for every title you open (max 2 at a time); while an episode is past 40 % the next episode is looked up in advance.
- PlaybackInfo waits up to 24 s (was 10 s) for a real answer, so the app is told the right way to play.

Measured here (2 GB sandbox, no ffmpeg): movie Play → first bytes 3.6-7.8 s, series episode 6.5 s, instead of 20 s to a failure.

### Control panel, red R icon, no Arabic sources

- **Control panel** (`/admin.html`, opens in its own window when you start `REFA3Y.exe`, or tray icon → *Control panel*; only the PC itself may use it):
  *Now playing* (what each TV / phone / browser is watching, with pause / resume / stop and block), *Sources* (switch extensions, repositories, Stremio add-ons and the hidden-browser streaming servers on or off), *Devices* (everything that connected, block / unblock by address or device id, recent requests) and *This PC* (CPU, RAM, disk, REFA3Y memory, performance profile Low / Balanced / Powerful, number of hidden browser pages, start-up loading, memory limit, restart / quit).
- Blocked devices get HTTP 403 on every request (both ports). The PC that runs REFA3Y can never be blocked.
- **Icon:** the red R of the REFA3Y logo (exe, tray, panel). `packaging/build-exe.py` rebuilds `dist\REFA3Y\REFA3Y.exe`.
- **Arabic sources are gone:** the 3rabi / 3rby repositories, the bundled plugins, the Arabic tab, and every extension whose language is Arabic or whose name is in Arabic letters are removed at every start and ignored when a repository is read. Subtitles in Arabic (OpenSubtitles) are still offered.

## Round 31 — speed
- **Auto source** (`embed:auto`): asks the streaming servers at the same time and plays the first one that really answers (`Embeds.race`). "VidSrc Direct" (`buzz`) needs no hidden browser (plain requests to the vidsrc.buzz player, ~2 s); the others use the hidden browser, several in parallel.
- Stream search starts when a title page opens (`POST /api/embeds/prewarm`) and at 45 % of an episode (next episode). Results are kept 15 min; the browser stays warm 30 min.
- Web UI: gzip/deflate, conditional 304, long cache for static files, deferred scripts, lazy hls.js, lazy images, stale-while-revalidate API cache in the browser, home lists cached on disk (`home-cache.json`).
- Player: skip intro (S), stall watchdog with automatic quality drop, shortcut help (? / H), faster HLS start.

## Website (Vercel)
`site/` is a static launcher page (enter your PC's address, press Open). In Vercel set **Root Directory = site**, Framework = Other. The REFA3Y server itself (Java) runs on your PC with `run.bat`; it cannot run on Vercel.
