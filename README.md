# CloudStreamPC

A small **Windows desktop app** that turns your PC into a streaming hub for your home network.

* It runs **CloudStream-style JavaScript extensions** inside an embedded **QuickJS** engine.
* It serves a **web interface on port 8787**. Open it from any phone, tablet, TV or other PC on the same Wi-Fi to browse, search and play.
* It manages **repositories** (lists of extensions): downloads the `.js` files, loads them, runs them.

> This is **not** a port of the Android app. There is no APK/DEX loading and no Android UI. Only the JavaScript extension bridge is implemented. Android `.cs3`/APK plugins are listed but never executed.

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

### Windows Firewall (important for other devices)

The first time it runs, Windows asks whether to allow **Java** (“OpenJDK Platform binary”) through the firewall. Tick **Private networks** and click *Allow*. If you missed the prompt:

1. *Windows Security → Firewall & network protection → Allow an app through firewall*.
2. Find **OpenJDK Platform binary** (or *Java(TM) Platform SE binary*), tick **Private**.
3. Or add an inbound rule for **TCP 8787**.

Also make sure your Wi-Fi network profile is set to **Private** (Settings → Network & Internet → Wi-Fi → your network).

## 3. First five minutes

1. Run `run.bat`. Open `http://localhost:8787` on the PC.
2. **Home** already shows the built-in **Demo** provider (open-license sample videos, an HLS test stream, an Arabic-named item, a 3-episode series). Click *Big Buck Bunny* → *Play*. This proves the whole pipeline works.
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
`https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json`, but it only contains Android `.cs3` plugins, which are shown as **“Android APK — not supported”**. Remove dead entries with *Remove* and add working ones with *Add repository*. Real playable content comes from **JavaScript** extensions/repositories (see below) – the built-in Demo is the only content out of the box.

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
| `search(query, page)` | `[{name, url, type, poster, year}]` |
| `load(url)` | `{title, description, poster, year, type, episodes: [{name, data, episode, season, poster}]}`. A movie is a single episode (or omit `episodes` and it is built for you). |
| `loadLinks(data)` | `[{url, quality, headers: {Referer: "..."}}]` |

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
An entry is **runnable** only if its URL ends in `.js`; anything else (`.cs3`, APK…) is stored and shown as *Android APK — not supported*.

On refresh a repo's entries are replaced, but extensions **you disabled stay disabled**. Disabling a repo disables its JS extensions; removing a repo deletes its extensions.

## 6. How the stream proxy works

`GET /api/proxy?url=<link>&h=<base64 JSON headers>`

* Forwards your headers (e.g. `Referer`), adds a normal browser `User-Agent` if none was given, forwards the player's `Range` header and returns `Accept-Ranges`/`Content-Range`, so **seeking works**. Bytes are **streamed**, never fully buffered.
* **HLS (`.m3u8`)** playlists are rewritten: every segment line and every `URI="…"` (variants, keys, subtitles) is made absolute and routed back through the proxy with the same headers. The whole chain works from any LAN device, without CORS problems.
* A link is routed through the proxy when it **carries headers**, is **`.m3u8`**, or when *“Route all streams through this PC”* is on. Otherwise the browser gets the direct URL.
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
| `GET /api/settings`, `POST …/pin {pin}`, `…/proxy-all {proxyAll}` | settings |

## 9. Troubleshooting

**Other devices can't open the address**
* Windows Firewall – allow Java on **Private** networks (see above), or open TCP 8787.
* Same Wi-Fi/router? **Guest networks** and some routers isolate devices (“AP/client isolation”). Use the main network.
* Wrong IP shown (VPN / virtual adapter)? Run `ipconfig`, take the IPv4 of your Wi-Fi/Ethernet adapter and use `http://<that-ip>:8787`.
* Port in use → set `CSPC_PORT` to another number.

**mDNS caveat:** CloudStreamPC advertises itself as `CloudStreamPC` (`_http._tcp`) on a best-effort basis. Many TVs/Android phones/Windows setups can't resolve `.local` names, and it can fail silently. **Typing the IP always works.**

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
