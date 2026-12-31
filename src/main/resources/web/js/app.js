/* CloudStreamPC web UI - vanilla JS, no build step. */
'use strict';

// ---------------------------------------------------------------- tiny helpers
const SITE = 'REFA3Y';   // the site name lives here and in index.html/theme.css only
const view = document.getElementById('view');

/** Hyperscript-style element builder. Text is always inserted as text (never HTML) so extension data can't inject markup. */
function h(tag, props, ...kids) {
  const el = document.createElement(tag);
  if (tag === 'img') { el.decoding = 'async'; if (!props || !props.loading) el.loading = 'lazy'; }   // pictures never block the page
  for (const [k, v] of Object.entries(props || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k === 'class') el.className = v;
    else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
    else if (k === 'value' || k === 'checked' || k === 'disabled') el[k] = v;
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid === null || kid === undefined || kid === false) continue;
    el.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
  }
  return el;
}
const LS = {
  get(k, d) { try { const v = localStorage.getItem(k); return v === null ? d : JSON.parse(v); } catch { return d; } },
  set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch { /* private mode */ } }
};
const SS = {
  get(k, d) { try { const v = sessionStorage.getItem(k); return v === null ? d : JSON.parse(v); } catch { return d; } },
  set(k, v) { try { sessionStorage.setItem(k, JSON.stringify(v)); } catch { } },
  del(k) { try { sessionStorage.removeItem(k); } catch { } }
};
function toast(msg, kind) {
  const t = h('div', { class: 'toast ' + (kind || '') }, msg);
  document.getElementById('toasts').append(t);
  setTimeout(() => t.remove(), kind === 'err' ? 6500 : 3200);
}

// ---------------------------------------------------------------- error popup + debug log
const ERRLOG = [];
let errRoot = null;
function hintFor(r) {
  const m = (r.message || '') + ' ' + JSON.stringify(r.details || {});
  if (/Cannot reach REFA3Y/i.test(m)) return 'The server window was closed or the PC went to sleep. Start REFA3Y again (run.bat) and reload this page.';
  if (/HTTP 404/.test(m) && /repo/i.test(m)) return 'That repository address does not exist (moved or deleted). Remove it or add its new URL.';
  if (/timed out|timeout/i.test(m)) return 'The site or extension was too slow. Try again; if it keeps happening the extension is probably broken or the site is blocking you.';
  if (/403|Cloudflare|forbidden/i.test(m)) return 'The video site refused the request (anti-bot / geo-block). Try another source, or turn on "Route all streams through this PC" in Settings.';
  if (r.source === 'player') return 'Try another quality/source, or turn on "Route all streams through this PC" in Settings. Some formats (e.g. .mkv / HEVC) cannot play in a browser.';
  if (/needs Android-only code/i.test(m)) return m + '. This Android plugin uses parts of Android that do not exist on a PC.';
  if (r.source === 'extension') return 'One extension failed. The others still work. Open Extensions → Reload on the broken one, or disable it.';
  return '';
}
function errReport() {
  const lines = ['REFA3Y error report', 'Version: ' + ((STATUS && STATUS.version) || '?'), 'Page: ' + location.href.replace(/pin=[^&]*/, 'pin=***'),
    'Browser: ' + navigator.userAgent, 'Time: ' + new Date().toString(), ''];
  ERRLOG.slice().reverse().forEach((r, i) => {
    lines.push('#' + (i + 1) + ' [' + r.source + '] ' + r.message + (r.count > 1 ? '  (x' + r.count + ')' : ''), '  when: ' + r.time, '  route: ' + r.route);
    for (const [k, v] of Object.entries(r.details || {})) lines.push('  ' + k + ': ' + (typeof v === 'string' ? v : JSON.stringify(v)));
    if (r.stack) lines.push('  stack:', r.stack.split('\n').map(x => '    ' + x).join('\n'));
    lines.push('');
  });
  return lines.join('\n');
}
function closeErrPopup() { if (errRoot) { errRoot.remove(); errRoot = null; } }
function renderErrPopup() {
  if (!ERRLOG.length) { closeErrPopup(); return; }
  const report = errReport();
  const ta = h('textarea', { class: 'errta', readonly: true, rows: 6, 'aria-label': 'Error report' }); ta.value = report;
  const copy = h('button', { class: 'primary', onclick: async () => {
    try { await navigator.clipboard.writeText(report); toast('Report copied', 'ok'); return; } catch { }
    ta.focus(); ta.select(); try { document.execCommand('copy'); toast('Report copied', 'ok'); } catch { toast('Press Ctrl+C to copy the selected text'); }
  } }, 'Copy report');
  const items = ERRLOG.slice().reverse().map((r, i) => {
    const d = h('details', { class: 'erritem' }, h('summary', null, h('span', { class: 'badge red' }, r.source), ' ', r.message.slice(0, 160), r.count > 1 ? ' (x' + r.count + ')' : ''));
    if (i === 0) d.open = true;
    const hint = hintFor(r);
    if (hint) d.append(h('div', { class: 'errhint' }, '💡 ' + hint));
    const rows = [['When', new Date(r.t).toLocaleTimeString()], ['Page', r.route]].concat(Object.entries(r.details || {}).map(([k, v]) => [k, typeof v === 'string' ? v : JSON.stringify(v)]));
    d.append(h('table', { class: 'errtbl' }, rows.map(([k, v]) => h('tr', null, h('th', null, k), h('td', null, String(v).slice(0, 600))))));
    if (r.stack) d.append(h('pre', { class: 'errstack' }, r.stack));
    return d;
  });
  const box = h('div', { class: 'modal errmodal', role: 'alertdialog', 'aria-label': 'Error details' },
    h('div', { class: 'errhead' }, h('h2', null, '⚠️ Something went wrong'), h('button', { class: 'x', onclick: closeErrPopup, 'aria-label': 'Close' }, '✕')),
    h('p', { class: 'muted small' }, ERRLOG.length + (ERRLOG.length === 1 ? ' problem was' : ' problems were') + ' recorded. Copy the report if you need help debugging.'),
    h('div', { class: 'errlist' }, items), ta,
    h('div', { class: 'row', style: 'margin-top:10px;justify-content:flex-end' },
      h('button', { onclick: () => { ERRLOG.length = 0; updateErrFab(); closeErrPopup(); } }, 'Clear'), copy, h('button', { onclick: closeErrPopup }, 'Close')));
  const bg = h('div', { class: 'modal-bg errbg', onclick: (e) => { if (e.target === bg) closeErrPopup(); } }, box);
  if (errRoot) errRoot.replaceWith(bg); else document.body.append(bg);
  errRoot = bg;
}
function updateErrFab() {
  let f = document.getElementById('errfab');
  if (!ERRLOG.length) { if (f) f.remove(); return; }
  if (!f) { f = h('button', { id: 'errfab', class: 'errfab', title: 'Show recorded errors', onclick: renderErrPopup }); document.body.append(f); }
  f.textContent = '🐞 ' + ERRLOG.length;
}
/** Record an error and pop up the debug dialog. Never throws. */
function reportError(source, err, details, opts) {
  try {
    const message = String((err && err.message) || err || 'Unknown error');
    const last = ERRLOG[ERRLOG.length - 1];
    if (last && last.source === source && last.message === message && Date.now() - last.t < 4000) { last.count++; last.t = Date.now(); if (errRoot) renderErrPopup(); return; }
    ERRLOG.push({ t: Date.now(), time: new Date().toISOString(), source, message, route: location.hash || '#/home', details: details || {}, count: 1,
      stack: err && err.stack ? String(err.stack).split('\n').slice(0, 8).join('\n') : '' });
    if (ERRLOG.length > 100) ERRLOG.shift();
    updateErrFab(); if (!(opts && opts.quiet)) renderErrPopup(); else if (errRoot) renderErrPopup();
  } catch { /* the error reporter must never break the app */ }
}
window.addEventListener('error', (ev) => {
  if (ev.target && ev.target !== window) return;              // resource load errors (posters etc.) have their own fallbacks
  if (/ResizeObserver/.test(ev.message || '')) return;
  if (!ev.filename && /^Script error/i.test(ev.message || '')) return; // foreign script (browser add-on), not ours
  reportError('script', ev.error || ev.message, { file: (ev.filename || '').replace(location.origin, '') + ':' + ev.lineno + ':' + ev.colno });
});
window.addEventListener('unhandledrejection', (ev) => { if (!(ev.reason && ev.reason.reported)) reportError('script', ev.reason || 'Unhandled promise rejection'); });
window.addEventListener('keydown', (e) => { if (e.key === 'Escape') closeErrPopup(); });
const loading = (msg) => h('div', { class: 'loading' }, h('span', { class: 'spinner' }), h('div', { style: 'margin-top:10px' }, msg || 'Loading…'));
function setView(...nodes) { view.replaceChildren(...nodes.flat()); }
const hashOf = (route, params) => '#/' + route + (params ? '?' + new URLSearchParams(params).toString() : '');
const ago = (ms) => {
  if (!ms) return 'never';
  const s = Math.max(1, Math.round((Date.now() - ms) / 1000));
  if (s < 60) return 'just now'; if (s < 3600) return Math.round(s / 60) + ' min ago';
  if (s < 86400) return Math.round(s / 3600) + ' h ago'; return Math.round(s / 86400) + ' d ago';
};

// ---------------------------------------------------------------- API + PIN handling
let PIN = SS.get('pin', '') || '';
let pinPrompt = null;

function askPin(message) {
  if (pinPrompt) return pinPrompt;
  pinPrompt = new Promise((resolve) => {
    const input = h('input', { type: 'password', placeholder: 'PIN', autocomplete: 'current-password', inputmode: 'numeric' });
    const msg = h('div', { class: 'err small' }, message || '');
    const bg = h('div', { class: 'modal-bg' });
    const submit = async () => {
      const candidate = input.value.trim();
      if (!candidate) return;
      try {
        const r = await fetch('/api/pin-check', { headers: { 'X-PIN': candidate } }).then(r => r.json());
        if (r.valid) { PIN = candidate; SS.set('pin', PIN); bg.remove(); pinPrompt = null; resolve(); loadFooter(); }
        else { msg.textContent = 'That PIN is not correct.'; input.select(); }
      } catch (e) { msg.textContent = 'Could not reach the PC. Is REFA3Y still running?'; }
    };
    input.addEventListener('keydown', (e) => { if (e.key === 'Enter') submit(); });
    bg.append(h('div', { class: 'modal' },
      h('h2', null, '🔒 PIN required'),
      h('div', { class: 'muted small' }, 'This REFA3Y is protected. Enter the PIN you set in Settings.'),
      input, msg, h('div', { class: 'row' }, h('button', { class: 'primary', onclick: submit }, 'Unlock'))));
    document.getElementById('modal-root').append(bg);
    setTimeout(() => input.focus(), 50);
  });
  return pinPrompt;
}

// ---- lists that rarely change (home rows, cast, title details) are answered from memory / the last visit's copy while a fresh one loads
const GET_CACHE = /^\/api\/(catalog|recent|anime|meta|cast|people|person|filters|groups)\b/, GET_PERSIST = /^\/api\/(catalog|recent|anime)\b/;
const MEMC = new Map(), FLIGHT = new Map(), FRESH_MS = 3 * 60e3, STALE_MS = 6 * 3600e3;
function memGet(path) {
  let e = MEMC.get(path);
  if (!e && GET_PERSIST.test(path)) { try { const raw = localStorage.getItem('cs.c:' + path); if (raw) { e = JSON.parse(raw); MEMC.set(path, e); } } catch { } }
  return e;
}
function memPut(path, data) {
  const e = { at: Date.now(), data }; MEMC.set(path, e);
  if (MEMC.size > 250) MEMC.delete(MEMC.keys().next().value);
  if (!GET_PERSIST.test(path)) return;
  try {
    const idx = JSON.parse(localStorage.getItem('cs.c.idx') || '[]').filter(p => p !== path); idx.push(path);
    while (idx.length > 40) localStorage.removeItem('cs.c:' + idx.shift());
    localStorage.setItem('cs.c.idx', JSON.stringify(idx)); localStorage.setItem('cs.c:' + path, JSON.stringify(e));
  } catch { try { Object.keys(localStorage).filter(k => k.startsWith('cs.c')).forEach(k => localStorage.removeItem(k)); } catch { } }
}
function revalidate(path, opts) {
  let p = FLIGHT.get(path); if (p) return p;
  p = apiNet(path, opts).then(d => { memPut(path, d); return d; }).finally(() => FLIGHT.delete(path));
  FLIGHT.set(path, p); return p;
}
function api(path, opts) {
  if (!(opts && opts.method && opts.method !== 'GET') && GET_CACHE.test(path)) {
    const e = memGet(path), age = e ? Date.now() - e.at : Infinity;
    if (age < FRESH_MS) return Promise.resolve(e.data);
    if (age < STALE_MS) { revalidate(path, { quiet: true }).catch(() => { }); return Promise.resolve(e.data); }
    return revalidate(path, opts);
  }
  return apiNet(path, opts);
}
async function apiNet(path, opts) {
  opts = opts || {};
  const method = opts.method || 'GET';
  const fail = (msg, details) => { const e = new Error(msg); e.reported = true; if (!opts.quiet) reportError('server', e, Object.assign({ request: method + ' ' + path.replace(/([?&])pin=[^&]*/, '$1pin=***') }, details)); throw e; };
  for (let attempt = 0; attempt < 5; attempt++) {
    const headers = Object.assign({}, opts.body ? { 'Content-Type': 'application/json' } : {}, PIN ? { 'X-PIN': PIN } : {});
    let r;
    try { r = await fetch(path, Object.assign({}, opts, { headers })); }
    catch (e) { fail('Cannot reach REFA3Y (is it still running on the PC?)', { network: String(e && e.message || e) }); }
    if (r.status === 401) { PIN = ''; SS.del('pin'); await askPin(attempt ? 'PIN was not accepted.' : ''); continue; }
    let text = '', data;
    try { text = await r.text(); data = JSON.parse(text); } catch { fail('The PC sent an unexpected reply (HTTP ' + r.status + ')', { http: r.status, response: text.slice(0, 300) }); }
    if (!r.ok || data.ok === false) fail(data.error || ('Request failed (HTTP ' + r.status + ')'), { http: r.status, response: text.slice(0, 500) });
    return data;
  }
  throw new Error('PIN required');
}
/** Background request: never shows an error popup, returns null on any failure (used for progress saving). */
async function bg(path, body) {
  try {
    const headers = Object.assign({}, body ? { 'Content-Type': 'application/json' } : {}, PIN ? { 'X-PIN': PIN } : {});
    const r = await fetch(path, body ? { method: 'POST', headers, body: JSON.stringify(body), keepalive: true } : { headers });
    if (!r.ok) return null;
    return await r.json();
  } catch { return null; }
}
const fmtTime = (sec) => { sec = Math.max(0, Math.round(sec)); const h2 = Math.floor(sec / 3600), m = Math.floor(sec % 3600 / 60), x = sec % 60;
  return (h2 ? h2 + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0'); };
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const post = (path, body) => api(path, { method: 'POST', body: JSON.stringify(body || {}) });

let STATUS = null;
async function loadStatus() { try { STATUS = await fetch('/api/status').then(r => r.json()); } catch { } return STATUS; }
async function loadFooter() {
  const s = await loadStatus();
  const f = document.getElementById('footer');
  if (!s) { f.textContent = SITE + ' — cannot reach the PC'; return; }
  f.textContent = `${SITE} · v${s.version} · ${s.repos} repositories · ${s.extensions.total} extensions (${s.extensions.runnable} JavaScript, ${s.extensions.enabledRunnable} enabled) · ${s.lanUrl}`;
}

// ---------------------------------------------------------------- shared UI pieces
const FILTERS = [['all', 'All'], ['movies', 'Movies'], ['tv', 'TV Series'], ['anime', 'Anime'], ['hindi', 'Hindi']];
const getFilter = () => { const f = LS.get('filter', 'all'); return FILTERS.some(x => x[0] === f) ? f : 'all'; };

function chips(current, onPick) {
  const wrap = h('div', { class: 'chips', role: 'group', 'aria-label': 'Filter' });
  FILTERS.forEach(([id, label]) => wrap.append(h('button', {
    class: 'chip' + (id === current ? ' on' : ''), type: 'button',
    onclick: () => { LS.set('filter', id); onPick(id); }
  }, label)));
  return wrap;
}

function colorFor(s) {
  let x = 0; for (const c of String(s)) x = (x * 31 + c.codePointAt(0)) >>> 0;
  const a = x % 360, b = (a + 40) % 360;
  return `linear-gradient(135deg,hsl(${a} 55% 38%),hsl(${b} 60% 24%))`;
}
function card(item, ext) {
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(item.name) },
    h('div', { class: 'ph', dir: 'auto' }, item.name));
  if (item.poster) {
    const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: item.poster });
    img.addEventListener('error', () => img.remove());
    poster.append(img);
  }
  const sub = [item.year].filter(Boolean).join(' · ');
  return h('a', { class: 'card', href: hashOf('details', { ext, url: item.url }) },
    poster, h('div', { class: 't', dir: 'auto' }, item.name), sub ? h('div', { class: 's' }, sub) : null);
}
// ---------------------------------------------------------------- grouped titles (one card per show, like a normal streaming app)
const GROUPS = SS.get('groups', {});
function rememberGroups(gs) {
  for (const g of gs) GROUPS[g.id] = { id: g.id, title: g.title, poster: g.poster, label: g.label, year: g.year, kind: g.kind, seasons: g.seasons,
    members: g.members.map(m => ({ ext: m.ext, url: m.url, name: m.name, season: m.season, poster: m.poster ? (m.poster.length < 600 ? m.poster : '') : '' })) };
  const ids = Object.keys(GROUPS); if (ids.length > 160) ids.slice(0, ids.length - 160).forEach(k => delete GROUPS[k]);
  SS.set('groups', GROUPS);
}
/** One card per movie / show: titles found on the extensions are folded into the matching Cinemeta entry (clean name, poster, year). */
function unifyResults(metas, groups, filter) {
  const want = metas.filter(m => filter === 'all' || (filter === 'movies' ? m.type === 'movie' : m.type === 'series'));
  const used = new Set(), out = [];
  want.forEach((m, i) => {
    const sq = m.name.toLowerCase().replace(/[^a-z0-9]+/g, '');
    const hit = groups.filter(g => !used.has(g.id) && g.title.toLowerCase().replace(/[^a-z0-9]+/g, '') === sq && (m.type === 'series' || !m.year || !g.year || Math.abs(g.year - m.year) <= 1));
    hit.forEach(g => used.add(g.id));
    const rank = hit.length ? Math.min(...hit.map(g => g.rank)) : 20 + i;
    out.push({ id: 'm' + m.imdb, imdb: m.imdb, kind: m.type === 'series' ? 'tv' : 'mv', title: m.name, poster: m.poster || '', year: m.year || null, label: m.type === 'series' ? 'TV Series' : 'Movie', seasons: [], members: hit.flatMap(g => g.members), rank, pop: typeof m.pop === 'number' ? m.pop : null });
  });
  for (const g of groups) if (!used.has(g.id)) out.push(g);
  return out;
}
function groupCard(g) {
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(g.title) }, h('div', { class: 'ph', dir: 'auto' }, g.title));
  if (g.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: g.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  const sub = [g.year, g.seasons.length > 1 ? g.seasons.length + ' seasons' : ''].filter(Boolean).join(' · ');
  const m0 = g.members[0] || {};
  const href = g.imdb ? hashOf('title', { imdb: g.imdb, q: g.title, year: g.year || '', t: g.kind === 'tv' ? 'tv' : 'movie' }) : hashOf('details', { g: g.id, ext: m0.ext, url: m0.url });
  const wl = g.imdb ? catalogWL({ title: g.title, year: g.year, poster: g.poster && g.poster.length < 3000 ? g.poster : '', type: g.kind === 'tv' ? 'tv' : 'movie' }) : groupWL(g);
  return h('a', { class: 'card', href },
    poster, wlButton(wl), h('div', { class: 't', dir: 'auto' }, g.title), sub ? h('div', { class: 's' }, sub) : null);
}
const DCACHE = new Map();
async function loadDetails(ext, url) {
  const k = ext + '|' + url, c = DCACHE.get(k);
  if (c && Date.now() - c.t < 10 * 60 * 1000) return c.d;
  const d = (await api('/api/load?ext=' + encodeURIComponent(ext) + '&url=' + encodeURIComponent(url))).details;
  DCACHE.set(k, { t: Date.now(), d });
  if (DCACHE.size > 60) DCACHE.delete(DCACHE.keys().next().value);
  return d;
}

// ---------------------------------------------------------------- everything in English (titles, descriptions, episode names)
// Arabic text is hidden the moment it appears, translated by the PC, and shown again in English.
// If translation is unavailable the text is transliterated into Latin letters locally, so no Arabic is ever left on screen.
const AR_CH = '\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF';
const AR_RE = new RegExp('[' + AR_CH + ']'), AR_WORD = new RegExp('[' + AR_CH + ']+', 'g');
const TRMAP = new Map(), TRBAD = new Set();
let trTimer = 0, trBusy = false;
const wantEnglish = () => LS.get('translate', true) !== false;
const AR_MAP = { 'ا': 'a', 'أ': 'a', 'إ': 'i', 'آ': 'aa', 'ٱ': 'a', 'ب': 'b', 'ت': 't', 'ث': 'th', 'ج': 'j', 'ح': 'h', 'خ': 'kh', 'د': 'd', 'ذ': 'dh', 'ر': 'r', 'ز': 'z', 'س': 's', 'ش': 'sh', 'ص': 's', 'ض': 'd', 'ط': 't', 'ظ': 'z', 'ع': 'a', 'غ': 'gh', 'ف': 'f', 'ق': 'q', 'ك': 'k', 'ک': 'k', 'ل': 'l', 'م': 'm', 'ن': 'n', 'ه': 'h', 'ة': 'a', 'و': 'w', 'ي': 'y', 'ى': 'a', 'ی': 'y', 'ء': '', 'ئ': 'y', 'ؤ': 'w', 'پ': 'p', 'چ': 'ch', 'ڤ': 'v', 'گ': 'g', '،': ',', '؟': '?', '؛': ';', '٪': '%', '٫': '.', '٬': ',', 'ـ': '' };
'٠١٢٣٤٥٦٧٨٩'.split('').forEach((c, i) => { AR_MAP[c] = String(i); });
const AR_VOWEL = new Set(['ا', 'أ', 'إ', 'آ', 'ٱ', 'و', 'ي', 'ى', 'ی', 'ة', 'ء', 'ئ', 'ؤ']);
/** Arabic letters -> Latin letters (last resort when the translator can't be reached). */
function translit(str) {
  return String(str).replace(AR_WORD, (w) => {
    w = w.replace(/[\u064B-\u065F\u0670]/g, '');
    let pre = ''; if (/^ال./.test(w) && w.length > 3) { pre = 'Al-'; w = w.slice(2); }
    const ch = [...w]; let out = '';
    ch.forEach((c, i) => {
      const m = AR_MAP[c]; if (m === undefined) { out += '-'; return; }
      out += m;
      const nx = ch[i + 1];
      if (m && /[a-z]/.test(m) && !AR_VOWEL.has(c) && nx && AR_MAP[nx] !== undefined && !AR_VOWEL.has(nx) && /[a-z]/.test(AR_MAP[nx] || '-')) out += 'a';
    });
    out = out.replace(/(.)\1\1+/g, '$1$1');
    return pre + (pre ? out.charAt(0).toUpperCase() : out.charAt(0).toUpperCase()) + out.slice(1);
  }).replace(/\s{2,}/g, ' ');
}
const ensureEnglish = (t) => (AR_RE.test(t || '') ? translit(t) : t);
function scheduleTranslate() { if (!wantEnglish()) return; clearTimeout(trTimer); trTimer = setTimeout(translatePass, 120); }
async function translateTexts(texts) {
  const need = [...new Set(texts.filter(t => AR_RE.test(t) && !TRMAP.has(t) && !TRBAD.has(t)))];
  for (let i = 0; i < need.length; i += 30) {
    const chunk = need.slice(i, i + 30);
    const r = await bg('/api/translate', { texts: chunk });
    chunk.forEach((t, j) => {
      const out = r && r.translations && r.translations[j];
      if (out && out.trim() && out !== t) TRMAP.set(t, out);
      else { TRBAD.add(t); setTimeout(() => TRBAD.delete(t), 60000); }
    });
  }
}
const SCAN_ROOTS = () => [view, document.getElementById('modal-root'), document.getElementById('toasts')].filter(Boolean);
const TR_SKIP = '.cs-player,[data-keep],textarea,input,script,style';
function arabicNodes() {
  const nodes = [];
  for (const root of SCAN_ROOTS()) {
    const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, { acceptNode(n) {
      if (!AR_RE.test(n.nodeValue)) return NodeFilter.FILTER_REJECT;
      const p = n.parentElement; if (!p || p.closest(TR_SKIP)) return NodeFilter.FILTER_REJECT;
      return NodeFilter.FILTER_ACCEPT; } });
    for (let n; (n = w.nextNode());) nodes.push(n);
  }
  return nodes;
}
/** Runs synchronously (before the browser paints): hide Arabic text, drop Arabic tooltips. */
function hideArabic() {
  for (const n of arabicNodes()) n.parentElement.classList.add('trwait');
  for (const root of SCAN_ROOTS()) {
    root.querySelectorAll('[title],[aria-label],[placeholder],[alt]').forEach(el => {
      if (el.closest(TR_SKIP)) return;
      if (AR_RE.test(el.getAttribute('title') || '')) el.removeAttribute('title');
      for (const a of ['aria-label', 'placeholder', 'alt']) { const v = el.getAttribute(a); if (v && AR_RE.test(v)) el.setAttribute(a, translit(v)); }
    });
  }
}
async function translatePass() {
  if (trBusy) { scheduleTranslate(); return; }
  trBusy = true;
  try {
    const nodes = arabicNodes();
    if (!nodes.length) return;
    const keyOf = (n) => n.nodeValue.trim();
    await Promise.race([translateTexts(nodes.map(keyOf)), sleep(7000)]);
    const parents = new Set();
    for (const n of nodes) {
      const k = keyOf(n);
      if (n.isConnected && k && n.nodeValue.trim() === k) n.nodeValue = n.nodeValue.replace(k, ensureEnglish(TRMAP.get(k) || k));
      if (n.parentElement) parents.add(n.parentElement);
    }
    for (const p of parents) if (!AR_RE.test(p.textContent)) { p.classList.remove('trwait'); p.classList.add('trdone'); }
  } finally { trBusy = false; }
}
/** English version of a string for places that aren't plain page text (player title, search queries ...). */
async function englishText(t) {
  if (!AR_RE.test(t || '')) return t;
  if (wantEnglish()) await Promise.race([translateTexts([t]), sleep(5000)]);
  return ensureEnglish(TRMAP.get(t) || t);
}
const trObserver = new MutationObserver(() => { if (!wantEnglish()) return; hideArabic(); scheduleTranslate(); });
SCAN_ROOTS().forEach(r => trObserver.observe(r, { childList: true, subtree: true, characterData: true }));

/** "Continue watching" row, filled from the PC so every device shows the same list. */
async function loadContinue(box) {
  const r = await bg('/api/progress?limit=15');
  const items = (r && r.items) || [];
  if (!items.length) { box.replaceChildren(); return; }
  const cards = items.map(it => {
    let st = null; try { st = JSON.parse(it.state); } catch { }
    if (!st) return null;
    const poster = h('div', { class: 'poster', style: 'background:' + colorFor(it.title) }, h('div', { class: 'ph', dir: 'auto' }, it.title));
    if (it.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: it.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
    const pct = it.durationMs > 0 ? Math.min(100, Math.round(it.positionMs * 100 / it.durationMs)) : 0;
    poster.append(h('div', { class: 'pbar' }, h('i', { style: 'width:' + pct + '%' })));
    const left = it.durationMs > 0 ? fmtTime((it.durationMs - it.positionMs) / 1000) + ' left' : '';
    const rm = h('button', { class: 'cwx', title: 'Remove from Continue watching', 'aria-label': 'Remove', onclick: async (ev) => {
      ev.stopPropagation(); ev.preventDefault(); await bg('/api/progress/remove', { key: it.key }); card.remove();
      if (!box.querySelector('.card')) box.replaceChildren();
    } }, '✕');
    const card = h('a', Object.assign({ class: 'card' }, st.goto ? { href: st.goto } : { href: '#/player', onclick: () => { SS.set('player', st); } }),
      poster, rm, h('div', { class: 't', dir: 'auto' }, it.title),
      h('div', { class: 's', dir: 'auto' }, [it.epName && it.epName !== it.title ? it.epName : '', it.positionMs ? left : 'Up next'].filter(Boolean).join(' · ')));
    return card;
  }).filter(Boolean);
  if (!cards.length) { box.replaceChildren(); return; }
  box.replaceChildren(scrollRow('Continue watching', cards));
}
const emptyNoExtensions = () => h('div', { class: 'empty' },
  h('h2', null, 'No extensions are switched on yet'),
  h('p', null, 'Extensions are what find movies and shows. Turn one on in ', h('a', { href: '#/extensions' }, 'Extensions'),
    ' or add more from ', h('a', { href: '#/repos' }, 'Repositories'), '.'));

// ---------------------------------------------------------------- pages
let renderToken = 0;
const pages = {};

pages.apps = function () {
  const apps = [
    { name: 'REFA3Y-Movies & Tv-Shows', sub: 'Movies and TV shows', href: '#/home', icon: 'R' },
    { name: 'Refa3y-tube', sub: 'Your channels', href: '#/tube', icon: '▶' }
  ];
  setView(h('div', { class: 'apps-home' },
    h('div', { class: 'apps-head' }, h('div', { class: 'apps-logo' }, 'REFA3Y'), h('p', null, 'Choose an app')),
    h('div', { class: 'apps-grid' }, apps.map(a => h(a.href ? 'a' : 'button',
      a.href ? { class: 'app-tile', href: a.href } : { class: 'app-tile', type: 'button', 'aria-label': a.name },
      h('span', { class: 'app-icon' }, a.icon),
      h('b', null, a.name),
      h('small', null, a.sub))))));
};

pages.tubeOldEmbed = async function (_p, token) {
  const msg = h('div', { class: 'tube-msg' });
  const chips = h('div', { class: 'tube-chips' });
  const note = h('div', { class: 'tube-note' });
  const grid = h('div', { class: 'tube-grid' }, h('div', { class: 'tube-empty' }, 'Loading your channels…'));
  const overlay = h('div', { class: 'tube-overlay', hidden: '' });
  const input = h('input', { class: 'tube-input', placeholder: 'Paste a channel link, @handle, channel ID, or video link…' });
  const addBtn = h('button', { class: 'tube-add', type: 'button' }, '＋ Add channel');
  const refreshBtn = h('button', { class: 'top-btn', type: 'button' }, '↻ Refresh');
  const wrap = h('div', { class: 'tube' },
    h('div', { class: 'tube-head' },
      h('a', { class: 'top-btn', href: '#/apps' }, '⌂ Back to Home'),
      h('div', { class: 'tube-logo' }, h('span', { class: 'tube-play' }, '▶'), ' Refa3y-tube'),
      refreshBtn),
    h('div', { class: 'tube-form' }, input, addBtn),
    msg, chips, note, grid, overlay);
  setView(wrap);

  function play(v) {
    const frame = document.createElement('iframe');
    frame.src = 'https://www.youtube-nocookie.com/embed/' + encodeURIComponent(v.id) + '?autoplay=1&rel=0';
    frame.allow = 'autoplay; fullscreen; encrypted-media; picture-in-picture';
    frame.allowFullscreen = true;
    frame.className = 'tube-frame';
    const close = h('button', { class: 'top-btn', type: 'button', onclick: () => { overlay.replaceChildren(); overlay.hidden = true; } }, '✕ Close');
    overlay.replaceChildren(
      h('div', { class: 'tube-player' }, frame,
        h('div', { class: 'tube-pbar' },
          h('b', { dir: 'auto' }, v.title),
          h('a', { class: 'top-btn', href: 'https://www.youtube.com/watch?v=' + encodeURIComponent(v.id), target: '_blank', rel: 'noopener' }, 'Open on YouTube'),
          close)));
    overlay.hidden = false;
  }

  async function load(refresh) {
    try {
      const data = await api('/api/tube/feed' + (refresh ? '?refresh=1' : ''));
      if (token !== renderToken) return;
      chips.replaceChildren(...(data.channels || []).map(c =>
        h('span', { class: 'tube-chip' }, c.name,
          h('button', { type: 'button', title: 'Remove ' + c.name, 'aria-label': 'Remove ' + c.name, onclick: async () => {
            await api('/api/tube/channels/remove', { method: 'POST', body: JSON.stringify({ id: c.id }) });
            toast('Removed ' + c.name); load(false);
          } }, '✕'))));
      const bits = [];
      if (data.cachedAt) bits.push('Cached ' + ago(data.cachedAt) + ' · updates every ' + (data.cacheTtlMinutes || 30) + ' min, Refresh forces it');
      (data.errors || []).forEach(e => bits.push('⚠ ' + e.channel + ': ' + e.error));
      note.textContent = bits.join('  ·  ');
      if (!data.channels || !data.channels.length) {
        grid.replaceChildren(h('div', { class: 'tube-empty' },
          h('h2', null, 'No channels yet'),
          h('p', null, 'Add your first channel above — paste its link or @handle and its newest videos will show up here.')));
        return;
      }
      if (!data.videos || !data.videos.length) {
        grid.replaceChildren(h('div', { class: 'tube-empty' }, 'No videos loaded yet — try Refresh.'));
        return;
      }
      grid.replaceChildren(...data.videos.map(v =>
        h('button', { class: 'tube-card', type: 'button', onclick: () => play(v) },
          h('span', { class: 'tube-thumb' }, h('img', { src: v.thumb, alt: '', loading: 'lazy', referrerpolicy: 'no-referrer' }), h('span', { class: 'tube-playbadge' }, '▶')),
          h('b', { dir: 'auto' }, v.title),
          h('small', null, v.channel + ' · ' + ago(Date.parse(v.published))))));
    } catch (e) {
      if (token !== renderToken) return;
      grid.replaceChildren(h('div', { class: 'tube-empty' }, e.message));
    }
  }

  async function add() {
    const value = input.value.trim();
    if (!value) { msg.textContent = 'Paste a channel link or @handle first.'; return; }
    addBtn.disabled = true; msg.textContent = 'Finding channel…';
    try {
      const r = await api('/api/tube/channels/add', { method: 'POST', body: JSON.stringify({ input: value }) });
      input.value = ''; msg.textContent = '';
      toast('Added ' + (r.channel && r.channel.name || 'channel'));
      load(false);
    } catch (e) { msg.textContent = e.message; }
    addBtn.disabled = false;
  }
  addBtn.addEventListener('click', add);
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') add(); });
  refreshBtn.addEventListener('click', () => { note.textContent = 'Refreshing…'; load(true); });
  load(false);
};

pages.tube = async function (_p, token) {
  let channels = [], downloaded = new Set(), selected = 'all', tab = 'videos', playlist = null, nextPage = null, loadingMore = false;
  const sideList = h('div', { class: 'tube-sidelist' });
  const msg = h('div', { class: 'tube-msg' });
  const note = h('div', { class: 'tube-note' });
  const grid = h('div', { class: 'tube-grid' });
  const tabsBox = h('div', { class: 'tube-tabs' });
  const titleEl = h('h1', { class: 'tube-title' }, 'All channels');
  const moreBtn = h('button', { class: 'tube-more', type: 'button', hidden: '' }, 'Load more');
  const overlay = h('div', { class: 'tube-overlay', hidden: '' });
  const input = h('input', { class: 'tube-input', placeholder: 'Channel link, @handle, ID, or video link…' });
  const addBtn = h('button', { class: 'tube-add', type: 'button' }, '＋ Add channel');
  const refreshBtn = h('button', { class: 'top-btn', type: 'button' }, '↻ Refresh');
  const side = h('aside', { class: 'tube-side' },
    h('a', { class: 'top-btn', href: '#/apps' }, '⌂ Back to Home'),
    h('div', { class: 'tube-logo' }, h('span', { class: 'tube-play' }, '▶'), ' Refa3y-tube'),
    sideList,
    h('div', { class: 'tube-sideform' }, input, addBtn, msg));
  const main = h('div', { class: 'tube-main' },
    h('div', { class: 'tube-head' }, titleEl, refreshBtn),
    tabsBox, note, grid, moreBtn);
  setView(h('div', { class: 'tube tube2' }, side, main, overlay));

  const fmtDur = (s) => { s = Math.round(s || 0); if (!s) return ''; const m = Math.floor(s / 60), x = s % 60, hh = Math.floor(m / 60); return hh ? hh + ':' + String(m % 60).padStart(2, '0') + ':' + String(x).padStart(2, '0') : m + ':' + String(x).padStart(2, '0'); };
  const fmtViews = (v) => !v || v < 0 ? '' : v >= 1e6 ? (v / 1e6).toFixed(1) + 'M views' : v >= 1e3 ? (v / 1e3).toFixed(1) + 'K views' : v + ' views';

  function paintSide() {
    const btn = (id, label) => h('button', {
      class: 'tube-sidebtn' + (selected === id && !playlist ? ' on' : ''), type: 'button',
      onclick: () => { selected = id; playlist = null; tab = 'videos'; load(false); }
    }, label);
    sideList.replaceChildren(
      btn('all', '▦ All channels'),
      ...channels.map(c => h('div', { class: 'tube-siderow' }, btn(c.id, c.name),
        h('button', { class: 'tube-sidex', type: 'button', title: 'Remove ' + c.name, 'aria-label': 'Remove ' + c.name, onclick: async () => {
          await api('/api/tube/channels/remove', { method: 'POST', body: JSON.stringify({ id: c.id }) });
          if (selected === c.id) selected = 'all';
          toast('Removed ' + c.name); load(false);
        } }, '✕'))));
  }

  function paintTabs() {
    if (selected === 'all' || playlist) { tabsBox.replaceChildren(); return; }
    tabsBox.replaceChildren(...[['videos', 'Videos'], ['shorts', 'Shorts'], ['playlists', 'Playlists'], ['live', 'Live']].map(([id, label]) =>
      h('button', { class: 'tube-tab' + (tab === id ? ' on' : ''), type: 'button', onclick: () => { tab = id; load(false); } }, label)));
  }

  async function download(v, btnEl) {
    btnEl.disabled = true; btnEl.textContent = '⬇ Queued…';
    try {
      await api('/api/tube/download', { method: 'POST', body: JSON.stringify({ id: v.id, title: v.title }) });
      const poll = async () => {
        const s = await api('/api/tube/download/status?id=' + encodeURIComponent(v.id));
        if (s.state === 'done') {
          downloaded.add(v.id);
          btnEl.disabled = false; btnEl.textContent = '⬇ Save file';
          btnEl.onclick = () => { location.href = '/api/tube/download/file?download=1&id=' + encodeURIComponent(v.id); };
          toast('Downloaded & cached: ' + v.title, 'ok'); return;
        }
        if (s.state === 'error') { btnEl.disabled = false; btnEl.textContent = '⬇ Retry download'; toast(s.error || 'Download failed', 'err'); return; }
        btnEl.textContent = '⬇ ' + (s.state === 'queued' ? 'Queued…' : 'Downloading' + (s.percent != null ? ' ' + s.percent + '%' : (s.size ? ' ' + Math.round(s.size / 1048576) + ' MB' : '…')));
        setTimeout(poll, 3000);
      };
      poll();
    } catch (e) { btnEl.disabled = false; btnEl.textContent = '⬇ Download'; toast(e.message, 'err'); }
  }

  let player = null;
  function closePlayer() {
    if (player) { try { player.destroy(); } catch { } player = null; }
    overlay.replaceChildren(); overlay.hidden = true;
  }
  async function play(v) {
    overlay.hidden = false;
    overlay.replaceChildren(h('div', { class: 'tube-empty' }, 'Finding stream…'));
    try {
      const s = await api('/api/tube/stream?id=' + encodeURIComponent(v.id));
      if (!window.CSPlayer) throw new Error('REFA3Y player failed to load');
      closePlayer(); overlay.hidden = false;
      player = CSPlayer.create({
        title: s.title || v.title, poster: v.thumb || '',
        onBack: closePlayer, getJson: (path) => api(path), getText: apiText, getPin: () => PIN,
        onError: (m, d) => reportError('player', m, d)
      });
      const dlBtn = h('button', { class: 'top-btn', type: 'button' }, downloaded.has(v.id) ? '⬇ Save file' : '⬇ Download');
      dlBtn.onclick = () => downloaded.has(v.id)
        ? (location.href = '/api/tube/download/file?download=1&id=' + encodeURIComponent(v.id))
        : download(v, dlBtn);
      overlay.replaceChildren(h('div', { class: 'tube-player' },
        h('div', { class: 'player-wrap' }, player.el),
        h('div', { class: 'tube-pbar' }, h('b', { dir: 'auto' }, s.title || v.title), dlBtn,
          h('button', { class: 'top-btn', type: 'button', onclick: closePlayer }, '✕ Close'))));
      player.setSources(s.links, s.subtitles || []);
      player.el.focus({ preventScroll: true });
    } catch (e) {
      overlay.replaceChildren(h('div', { class: 'tube-empty' }, e.message,
        h('div', null, h('button', { class: 'top-btn', type: 'button', onclick: closePlayer }, '✕ Close'))));
    }
  }
  window.__playerLeave = () => closePlayer();

  function card(v) {
    if (v.kind === 'playlist') {
      return h('div', { class: 'tube-card2' },
        h('button', { class: 'tube-thumbbtn', type: 'button', onclick: () => { playlist = v; load(false); } },
          h('span', { class: 'tube-thumb' }, h('img', { src: v.thumb, alt: '', loading: 'lazy', referrerpolicy: 'no-referrer' }),
            h('span', { class: 'tube-playbadge' }, '☰'))),
        h('b', { dir: 'auto' }, v.title),
        h('small', null, 'Playlist' + (v.count > 0 ? ' · ' + v.count + ' videos' : '') + (v.channel ? ' · ' + v.channel : '')));
    }
    const dlBtn = h('button', { class: 'tube-dl', type: 'button' }, downloaded.has(v.id) ? '⬇ Cached · Save' : '⬇ Download');
    const prewarm = () => { if (!v._warm) { v._warm = true; bg('/api/tube/stream?id=' + encodeURIComponent(v.id)); } };
    dlBtn.onclick = () => downloaded.has(v.id)
      ? (location.href = '/api/tube/download/file?download=1&id=' + encodeURIComponent(v.id))
      : download(v, dlBtn);
    const meta = [v.channel, fmtDur(v.duration), fmtViews(v.views),
      v.publishedAt ? ago(v.publishedAt) : (v.published || ''), v.live ? '🔴 LIVE' : ''].filter(Boolean).join(' · ');
    return h('div', { class: 'tube-card2' },
      h('button', { class: 'tube-thumbbtn', type: 'button', onclick: () => play(v), onmouseenter: prewarm, ontouchstart: prewarm },
        h('span', { class: 'tube-thumb' + (v.kind === 'short' ? ' short' : '') },
          h('img', { src: v.thumb, alt: '', loading: 'lazy', referrerpolicy: 'no-referrer' }),
          h('span', { class: 'tube-playbadge' }, '▶'))),
      h('b', { dir: 'auto' }, v.title),
      h('small', null, meta),
      dlBtn);
  }

  async function load(refresh, append) {
    paintSide(); paintTabs();
    const ch = channels.find(c => c.id === selected);
    titleEl.textContent = playlist ? '☰ ' + playlist.title : selected === 'all' ? 'All channels' : (ch ? ch.name : 'Channel');
    if (!append) { grid.replaceChildren(h('div', { class: 'tube-empty' }, 'Loading…')); nextPage = null; moreBtn.hidden = true; }
    try {
      let data;
      if (playlist) data = await api('/api/tube/playlist?id=' + encodeURIComponent(playlist.id) +
        (append && nextPage ? '&page=' + encodeURIComponent(nextPage) : '') + (refresh ? '&refresh=1' : ''));
      else if (selected === 'all') data = await api('/api/tube/feed' + (refresh ? '?refresh=1' : ''));
      else data = await api('/api/tube/catalog?channel=' + encodeURIComponent(selected) + '&tab=' + tab +
        (append && nextPage ? '&page=' + encodeURIComponent(nextPage) : '') + (refresh ? '&refresh=1' : ''));
      if (token !== renderToken) return;
      if (data.channels) channels = data.channels;
      const items = data.items || data.videos || [];
      nextPage = data.nextPage || null;
      moreBtn.hidden = !nextPage;
      const bits = [];
      if (playlist) bits.push('Playlist — Back to channel from the sidebar');
      if (data.cachedAt) bits.push((data.fromCache ? 'Cached ' : 'Updated ') + ago(data.cachedAt));
      if (data.staleError) bits.push('⚠ ' + data.staleError);
      (data.errors || []).forEach(e => bits.push('⚠ ' + e.channel + ': ' + e.error));
      note.textContent = bits.join('  ·  ');
      paintSide(); paintTabs();
      if (!channels.length && selected === 'all') {
        grid.replaceChildren(h('div', { class: 'tube-empty' }, h('h2', null, 'No channels yet'),
          h('p', null, 'Add your first channel in the sidebar — paste its link or @handle.')));
        return;
      }
      if (!items.length && !append) {
        grid.replaceChildren(h('div', { class: 'tube-empty' }, 'Nothing here yet — try Refresh or another tab.'));
        return;
      }
      const cards = items.map(card);
      if (append) grid.append(...cards); else grid.replaceChildren(...cards);
      if (!append) items.filter((x) => x.kind !== 'playlist' && !downloaded.has(x.id)).slice(0, 3)
        .forEach((x, i) => setTimeout(() => bg('/api/tube/stream?id=' + encodeURIComponent(x.id)), 1500 + i * 4000));
    } catch (e) {
      if (token !== renderToken) return;
      if (!append) grid.replaceChildren(h('div', { class: 'tube-empty' }, e.message));
      else toast(e.message, 'err');
    }
  }

  moreBtn.addEventListener('click', async () => {
    if (loadingMore || !nextPage) return;
    loadingMore = true; moreBtn.disabled = true; moreBtn.textContent = 'Loading…';
    await load(false, true);
    loadingMore = false; moreBtn.disabled = false; moreBtn.textContent = 'Load more';
  });
  refreshBtn.addEventListener('click', () => load(true));
  async function add() {
    const value = input.value.trim();
    if (!value) { msg.textContent = 'Paste a channel link or @handle first.'; return; }
    addBtn.disabled = true; msg.textContent = 'Finding channel…';
    try {
      const r = await api('/api/tube/channels/add', { method: 'POST', body: JSON.stringify({ input: value }) });
      input.value = ''; msg.textContent = '';
      if (r.channels) channels = r.channels;
      if (r.channel) selected = r.channel.id;
      playlist = null; tab = 'videos';
      toast('Added ' + (r.channel && r.channel.name || 'channel'), 'ok');
      load(false);
    } catch (e) { msg.textContent = e.message; }
    addBtn.disabled = false;
  }
  addBtn.addEventListener('click', add);
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') add(); });

  try {
    const [chRes, dlRes] = await Promise.all([api('/api/tube/channels'), api('/api/tube/downloads').catch(() => ({ downloads: [] }))]);
    channels = chRes.channels || [];
    downloaded = new Set((dlRes.downloads || []).map(d => d.id));
  } catch (e) { msg.textContent = e.message; }
  if (token === renderToken) load(false);
};

pages.home = async function (_p, token) {
  const filter = getFilter();
  const s = STATUS || await loadStatus();
  const banner = s ? h('div', { class: 'banner', style: 'margin-top:10px' }, '📱 Open on other devices: ', h('code', null, s.lanUrl),
    s.hostUrl ? ['or ', h('code', null, s.hostUrl)] : null,
    h('a', { href: '#/settings', class: 'small' }, 'Not working?')) : null;
  const heroBox = h('div', null, h('div', { class: 'hero' }, loading('Loading…')));
  const holder = h('div', null);
  const cwBox = h('div');
  setView(heroBox, brandTiles(), cwBox, chips(filter, () => route()), holder);
  let data;
  try { data = await api('/api/home?filter=' + encodeURIComponent(filter) + (pages.home.force ? '&refresh=1' : '')); }
  catch (e) { if (token !== renderToken) return; heroBox.replaceChildren(catalogHero()); holder.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
  pages.home.force = false;
  if (token !== renderToken) return;
  loadContinue(cwBox);
  const ok = data.providers.filter(p => !p.error), bad = data.providers.filter(p => p.error);
  const out = [];
  const real = bad.filter(p => !/no home sections/i.test(p.error || '')); if (real.length) reportError('extension', real.length + ' extension(s) failed on the home page', Object.fromEntries(real.map(p => [p.provider, p.error])), { quiet: true });
  if (!data.providers.length) {
    out.push(filter === 'all' ? emptyNoExtensions()
      : h('div', { class: 'empty' }, h('h2', null, 'Nothing found for \"' + (FILTERS.find(f => f[0] === filter) || [0, filter])[1] + '\"'), h('p', null, 'None of your enabled extensions returned anything for this filter. Try ', h('a', { href: '#', onclick: (e) => { e.preventDefault(); LS.set('filter', 'all'); route(); } }, 'All'), '.')));
  }
  // merge same-named rows from every extension and collapse repeated shows into single cards
  const rowsByTitle = new Map();
  for (const p of ok) {
    const secs = (p.sections && p.sections.length) ? p.sections : ((p.items && p.items.length) ? [{ title: 'Popular', items: p.items }] : []);
    for (const sec of secs) {
      const t = String(sec.title || 'Popular').trim() || 'Popular', k = t.toLowerCase();
      if (!rowsByTitle.has(k)) rowsByTitle.set(k, { title: t, entries: [] });
      (sec.items || []).forEach((it, i) => rowsByTitle.get(k).entries.push({ item: it, ext: p.internalName, rank: i }));
    }
  }
  let shown = 0; const heroPool = [];
  for (const { title, entries } of rowsByTitle.values()) {
    if (shown >= 40) break;
    const groups = Group.groupItems(entries).slice(0, 40);
    if (!groups.length) continue;
    rememberGroups(groups); shown++;
    for (const g of groups.slice(0, 6)) if (g.poster && !heroPool.some(x => x.id === g.id)) heroPool.push(g);
    out.push(scrollRow(title, groups.map(groupCard)));
  }
  const hero = heroPool.length >= 2 ? heroFromGroups(heroPool.slice(0, 7)) : catalogHero();
  heroBox.replaceChildren(hero);
  if (!shown && ok.length) out.push(h('div', { class: 'empty' }, h('h2', null, 'Nothing to show yet'), h('p', null, 'None of your sources returned titles for the home page. Try ', h('b', null, 'Refresh home'), ' or use Search.')));
  if (bad.length && shown) out.push(h('div', { class: 'muted small' }, 'Some sources did not respond, so a few rows may be missing.'));
  out.push(banner);
  out.push(h('div', { class: 'row', style: 'margin-top:14px' }, h('button', { onclick: () => { pages.home.force = true; route(); } }, '↻ Refresh home')));
  holder.replaceChildren(...out);
};

/** Titles at or above this Cinemeta popularity are "well-known". Everything else is hidden behind "Show weird stuff". */
const FAMOUS_POP = 0.3;
// well-known = popular in Cinemeta AND the name really matches the search (relevance bucket 5 or better; a fuzzy-only match is 6)
const isFamous = (g, q) => !!g.imdb && typeof g.pop === 'number' && g.pop >= FAMOUS_POP && relevance(g, q) <= 5;

pages.search = async function (p, token) {
  const filter = getFilter();
  const q = p.get('q') || '';
  const input = h('input', { type: 'search', class: 'grow', placeholder: 'Search movies and shows…', value: q, 'aria-label': 'Search', enterkeyhint: 'search' });
  const go = () => { const v = input.value.trim(); if (v) location.hash = hashOf('search', { q: v }); else toast('Type something to search for'); };
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') go(); });
  const holder = h('div');
  setView(h('div', { class: 'row', style: 'margin-top:22px' }, input, h('button', { class: 'primary', onclick: go }, 'Search')),
    chips(filter, () => route()), holder);
  if (!q) { holder.append(h('div', { class: 'empty' }, 'Type a title above and press Enter. Every enabled extension is searched at once.')); input.focus(); return; }
  holder.append(loading('Searching for \"' + q + '\"…'));
  const metaP = ['all', 'movies', 'tv'].includes(filter) ? api('/api/meta/search?q=' + encodeURIComponent(q)).then(r => r.results || [], () => []) : Promise.resolve([]);
  let data;
  try { data = await api('/api/search?q=' + encodeURIComponent(q) + '&filter=' + encodeURIComponent(filter)); }
  catch (e) { if (token !== renderToken) return; holder.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const out = [];
  if (!data.providers.length) out.push(emptyNoExtensions());
  const bad = data.providers.filter(x => x.error);
  const good = data.providers.filter(x => !x.error);
  if (bad.length) reportError('extension', bad.length + ' extension(s) failed while searching', Object.fromEntries(bad.map(p => [p.provider, p.error])), { quiet: true });
  const entries = [];
  for (const g of good) (g.items || []).forEach((it, i) => entries.push({ item: it, ext: g.internalName, rank: i }));
  const groups = unifyResults(await metaP, Group.groupItems(entries), filter);
  rememberGroups(groups.filter(x => !x.imdb));
  const famous = groups.filter(g => isFamous(g, q)), weird = groups.filter(g => !isFamous(g, q));
  let showWeird = false;
  const gridBox = h('div');
  const weirdBtn = h('button', { class: 'chip', type: 'button', onclick: () => { showWeird = !showWeird; drawGrid(); } }, '');
  const drawGrid = () => {
    const mode = getSort();
    const top = sortGroups(famous, mode, q);
    const parts = [];
    if (top.length) parts.push(h('div', { class: 'grid' }, top.map(groupCard)));
    else parts.push(h('div', { class: 'empty' }, h('h2', null, 'No well-known titles for \"' + q + '\"'), h('p', null, weird.length ? 'Tap \"Show weird stuff\" to see the other results.' : 'Try a shorter title or a different spelling.')));
    if (showWeird && weird.length) {
      parts.push(h('h3', { class: 'muted', style: 'margin:22px 0 10px;font-size:15px' }, 'Other results (not well-known titles)'));
      parts.push(h('div', { class: 'grid' }, sortGroups(weird, mode, q).map(groupCard)));
    }
    gridBox.replaceChildren(...parts);
    weirdBtn.textContent = showWeird ? 'Hide weird stuff' : 'Show weird stuff (' + weird.length + ')';
    weirdBtn.classList.toggle('on', showWeird);
    weirdBtn.style.display = weird.length ? '' : 'none';
  };
  if (groups.length) {
    const bar = h('div'); const drawBar = () => bar.replaceChildren(sortBar(getSort(), (m) => { LS.set('sort', m); drawBar(); drawGrid(); }), weirdBtn);
    drawBar(); drawGrid();
    out.push(bar, gridBox);
  }
  else if (good.length) out.push(h('div', { class: 'empty' }, h('h2', null, 'No results for \"' + q + '\"'), h('p', null, 'Try a shorter title or a different spelling.')));
  if (bad.length && groups.length) out.push(h('div', { class: 'muted small', style: 'margin-top:14px' }, 'Some sources did not respond, so a few titles may be missing. Search again in a moment to retry.'));
  else if (bad.length) out.push(h('div', { class: 'muted small', style: 'margin-top:14px' }, 'Some sources did not respond. Search again in a moment, or tap 🐞 for details.'));
  holder.replaceChildren(...out);
};

/** Episode number from the `episode` field or from names like "Episode 12", "E12", "الحلقة 12", "12". */
function epNumber(e) {
  if (e.episode !== undefined && e.episode !== null && e.episode !== '' && Number.isFinite(+e.episode)) return +e.episode;
  const n = String(e.name || '');
  const m = /(?:episode|ep\.?|e|الحلقة|حلقة|#)\s*0*(\d{1,4})(?!\d)/i.exec(n) || /(?:^|[\s\-:·])0*(\d{1,4})\s*$/.exec(n);
  return m ? +m[1] : null;
}
/** Seasons ascending, episodes 1,2,3 ... (sources often list them newest-first or in random order). */
function sortEpisodes(eps) {
  const a = eps.map((e, i) => ({ e, i, s: Number.isFinite(+e.season) ? +e.season : 0, n: epNumber(e) }));
  if (a.every(x => x.n !== null)) { a.sort((x, y) => x.s - y.s || x.n - y.n || x.i - y.i); return a.map(x => x.e); }
  let up = 0, down = 0;
  for (let k = 1; k < a.length; k++) if (a[k].n !== null && a[k - 1].n !== null && a[k].s === a[k - 1].s) { if (a[k].n > a[k - 1].n) up++; else if (a[k].n < a[k - 1].n) down++; }
  if (down > up) a.reverse();
  a.sort((x, y) => x.s - y.s);   // stable: keeps the (possibly reversed) order inside each season
  return a.map(x => x.e);
}
/** English episode names + proper order, ready to show. */
async function prepEpisodes(eps) {
  const names = eps.map(e => e.name || '').filter(n => AR_RE.test(n));
  if (names.length && wantEnglish()) await Promise.race([translateTexts(names), sleep(6000)]);
  const fixed = eps.map(e => AR_RE.test(e.name || '') ? Object.assign({}, e, { name: ensureEnglish(TRMAP.get(e.name) || e.name) }) : e);
  return sortEpisodes(fixed);
}
const genericEp = /^\s*(?:episode|ep\.?|e|الحلقة|حلقة)\s*\d+\s*$/i;
/** Fills each episode row with how far you got (bar + "12:30 left" / "Watched"). Silent if the PC can't be reached. */
async function decorateProgress(rows, ext) {
  const r = await bg('/api/progress/episodes', { items: rows.map(x => ({ ext, data: x.ep.data })) });
  if (!r || !r.items) return;
  r.items.forEach((p, i) => {
    const row = rows[i]; if (!row || !p || !row.el.isConnected) return;
    const dur = p.durationMs, pos = p.positionMs;
    const pct = p.finished ? 100 : (dur > 0 ? Math.min(100, Math.round(pos * 100 / dur)) : 0);
    if (!pct) return;
    row.el.classList.add(p.finished ? 'done' : 'partial');
    row.el.append(h('span', { class: 'epbar' }, h('i', { style: 'width:' + pct + '%' })));
    row.status.textContent = p.finished ? '✓ Watched' : fmtTime((dur - pos) / 1000) + ' left';
    row.play.textContent = p.finished ? 'Replay ▶' : 'Resume ▶';
  });
}
function backOrHome() { if (NAV > 0) history.back(); else location.hash = '#/home'; }

pages.details = async function (p, token) {
  const gid = p.get('g'), ext0 = p.get('ext'), url0 = p.get('url');
  let g = gid ? GROUPS[gid] : null;
  if (!g && (!ext0 || !url0)) { setView(h('div', { class: 'empty' }, 'Nothing selected. ', h('a', { href: '#/home' }, 'Go home'))); return; }
  if (!g) g = { id: '', title: '', poster: '', label: '', year: null, kind: 'mv', seasons: [], members: [{ ext: ext0, url: url0, name: '', season: null, poster: '' }] };
  setView(loading('Loading…'));
  const known = g.members.filter(m => m.season != null), unknown = g.members.filter(m => m.season == null);
  const seasonNums = [...new Set(known.map(m => m.season))].sort((a, b) => a - b);
  const tabbed = seasonNums.length > 0;
  const failPage = (e) => { if (token !== renderToken) return; setView(h('div', { class: 'empty' }, h('h1', null, g.title || 'Couldn\'t open this'), h('p', { class: 'err' }, e.message), h('button', { onclick: backOrHome }, '← Back'))); };
  const seasonData = new Map();
  /** Episodes for one season: try every source that has it until one answers. */
  async function loadSeason(n) {
    if (seasonData.has(n)) return seasonData.get(n);
    const cands = [...known.filter(m => m.season === n), ...unknown];
    let lastErr = null;
    for (const m of cands) {
      try {
        const d = await loadDetails(m.ext, m.url);
        let eps = d.episodes || [];
        if (m.season == null) eps = eps.filter(e => (e.season || 1) === n);
        if (!eps.length) continue;
        eps = await prepEpisodes(eps);
        const r = { d, m, eps }; seasonData.set(n, r); return r;
      } catch (e) { lastErr = e; }
    }
    throw lastErr || new Error('No episodes were found for season ' + n);
  }
  async function loadWhole() {
    let lastErr = null;
    for (const m of g.members) { try { const d = await loadDetails(m.ext, m.url); return { d, m, eps: await prepEpisodes(d.episodes || []) }; } catch (e) { lastErr = e; } }
    throw lastErr || new Error('Nothing found');
  }
  let first;
  try { first = tabbed ? null : await loadWhole(); } catch (e) { failPage(e); return; }
  if (token !== renderToken) return;

  const title = await englishText(g.title || (first && first.d.title) || '');
  if (token !== renderToken) return;
  const posterUrl = g.poster || (first && first.d.poster) || '';
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(title) }, h('div', { class: 'ph', dir: 'auto' }, title));
  if (posterUrl) { const img = h('img', { alt: '', referrerpolicy: 'no-referrer', src: posterUrl }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  const descEl = h('p', { dir: 'auto' }, first ? (first.d.description || 'No description available.') : '');
  const metaBits = [g.year || (first && first.d.year), seasonNums.length > 1 ? seasonNums.length + ' seasons' : ''].filter(Boolean);
  const epsBox = h('div');
  const seasonBar = h('div', { class: 'chips seasons', role: 'group', 'aria-label': 'Seasons' });

  function renderEpisodes(r, seasonNo) {
    const eps = r.eps, multi = eps.length > 1;
    const tag = (e, i) => { const num = e.episode ?? i + 1, sn = seasonNo ?? e.season; return multi ? (sn ? `S${sn}·E${num}` : `E${num}`) : ''; };
    const rows = [];
    const play = (e, i) => {
      const pretty = (x, k) => [tag(x, k), x.name && !genericEp.test(x.name) ? x.name : ''].filter(Boolean).join(' · ') || x.name;
      const epList = eps.map((x, k) => ({ name: pretty(x, k), data: x.data, season: seasonNo ?? x.season, episode: x.episode ?? k + 1 }));
      if (seasonNo != null) SS.set('ssel:' + g.id, seasonNo);
      const pst = posterUrl && posterUrl.length < 3000 ? posterUrl : '';
      SS.set('player', { ext: r.m.ext, data: e.data, title: title + (multi ? ' — ' + epList[i].name : ''), poster: pst, url: r.m.url, back: location.hash, idx: i, episodes: epList, seriesTitle: title, year: g.year || (first && first.d.year) || '' });
      location.hash = '#/player';
    };
    const epBtn = (e, i) => {
      const status = h('span', { class: 'epst' }), playLab = h('span', { class: 'play' }, 'Play ▶');
      const el = h('button', { class: 'ep', onclick: () => play(e, i) },
        multi ? h('span', { class: 'n' }, seasonNo ?? e.season ? `S${seasonNo ?? e.season}·E${e.episode ?? i + 1}` : (e.episode ? 'E' + e.episode : '#' + (i + 1))) : h('span', { class: 'n' }, '▶'),
        h('span', { class: 'epname' }, h('span', { dir: 'auto' }, e.name), status), playLab);
      rows.push({ el, ep: e, status, play: playLab });
      return el;
    };
    const seasons = [...new Set(eps.map(e => e.season || 0))].sort((x, y) => x - y);
    const node = (seasonNo == null && multi && seasons.length > 1)
      ? h('div', null, seasons.map(sn => h('div', null, h('h3', null, sn ? 'Season ' + sn : 'Episodes'), h('div', { class: 'eps' }, eps.map((e, i) => (e.season || 0) === sn ? epBtn(e, i) : null)))))
      : h('div', { class: 'eps' }, eps.map(epBtn));
    epsBox.replaceChildren(h('h2', null, multi ? 'Episodes' : 'Watch'), node);
    decorateProgress(rows, r.m.ext);
  }

  async function showSeason(n) {
    SS.set('ssel:' + g.id, n);
    seasonBar.querySelectorAll('.chip').forEach(c => c.classList.toggle('on', Number(c.dataset.s) === n));
    epsBox.replaceChildren(loading('Loading season ' + n + '…'));
    try {
      const r = await loadSeason(n);
      if (token !== renderToken) return;
      if (!first) { first = r; descEl.textContent = r.d.description || 'No description available.'; }
      else if (!descEl.textContent || descEl.textContent === 'No description available.') descEl.textContent = r.d.description || descEl.textContent;
      if (Number(seasonBar.querySelector('.chip.on')?.dataset.s) !== n) return;
      renderEpisodes(r, n);
    } catch (e) { if (token !== renderToken) return; epsBox.replaceChildren(h('div', { class: 'empty err' }, e.message, h('div', null, h('button', { onclick: () => { seasonData.delete(n); showSeason(n); } }, 'Try again')))); }
  }

  if (tabbed) {
    seasonNums.forEach(n => seasonBar.append(h('button', { class: 'chip', type: 'button', 'data-s': n, onclick: () => showSeason(n) }, 'Season ' + n)));
    if (seasonNums.length < 2) seasonBar.classList.add('single');
  }
  const dgroup = Object.assign({}, g, { id: g.id || 'u' + (gid || ext0 + '|' + url0).replace(/\W/g, '').slice(-24) });
  const playNow = () => { const b = epsBox.querySelector('.ep.partial') || epsBox.querySelector('.ep:not(.done)') || epsBox.querySelector('.ep'); if (b) b.click(); else toast('Still loading — one moment…'); };
  setView(posterUrl && posterUrl.length < 3000 ? h('div', { class: 'dbg', style: 'background-image:url("' + posterUrl.replace(/["\\]/g, '') + '")' }) : null,
    h('div', { class: 'row', style: 'margin:22px 0 12px' }, h('button', { onclick: backOrHome }, '← Back')),
    h('div', { class: 'details' }, poster, h('div', null,
      h('h1', { dir: 'auto' }, title),
      h('div', { class: 'muted' }, metaBits.join(' · ')),
      h('div', { class: 'hbtns' }, h('button', { class: 'pill play', onclick: playNow }, '▶ Play'), wlPill(groupWL(Object.assign(dgroup, { title, poster: posterUrl.length < 3000 ? posterUrl : '' })))),
      descEl,
      tabbed && seasonNums.length > 1 ? seasonBar : null,
      epsBox)));
  if (tabbed) {
    const saved = SS.get('ssel:' + g.id, null);
    showSeason(saved != null && seasonNums.includes(saved) ? saved : seasonNums[0]);
  } else renderEpisodes(first, null);
};

pages.player = async function (_p, token) {
  const st = SS.get('player', null);
  if (!st) { setView(h('div', { class: 'empty' }, 'Nothing is playing. ', h('a', { href: '#/home' }, 'Pick something from Home'))); return; }
  if (!window.CSPlayer) { setView(h('div', { class: 'empty err' }, 'The video player failed to load (js/player.js). Reload the page; if it keeps happening, rebuild REFA3Y.')); return; }
  const tc = st.tctx || null;   // opened from the title page: servers can be switched and progress is kept per episode, not per server
  const multiEp = !tc && !!(st.episodes && st.episodes.length > 1);
  const curEp = multiEp ? st.episodes[st.idx] : null;
  const nextEp = tc ? (tc.next ? { name: tc.next.label, data: '' } : null) : (multiEp && st.idx + 1 < st.episodes.length ? st.episodes[st.idx + 1] : null);
  const goBack = () => { if (NAV > 0) history.back(); else location.hash = st.back || '#/home'; };   // Back = the page you came from, never a second copy of it
  const goNext = () => {
    if (!nextEp) return;
    if (tc) { TF.next(tc); return; }
    SS.set('player', Object.assign({}, st, { idx: st.idx + 1, data: nextEp.data, title: (st.seriesTitle || '') + ' — ' + nextEp.name }));
    route();
  };
  const P = CSPlayer.create({
    title: st.title, poster: st.poster || '',
    meta: { query: st.seriesTitle || st.title, year: st.year || '', season: tc ? (tc.tv ? tc.season : '') : (multiEp ? (curEp.season || 1) : ''), episode: tc ? (tc.tv ? tc.episode : '') : (multiEp ? (curEp.episode || st.idx + 1) : '') },
    servers: tc && tc.srcs && tc.srcs.length > 1 ? tc.srcs : null, serverId: tc ? tc.srcId : '', onServer: tc ? ((id) => TF.switchServer(tc, id)) : null,
    onBack: goBack, onNext: nextEp ? goNext : null, nextLabel: nextEp ? nextEp.name : '',
    getJson: (path) => api(path), getText: apiText, getPin: () => PIN,
    onError: (m, d) => reportError('player', m, d)
  });
  const video = P.video;
  setView(h('div', { class: 'player-wrap' }, P.el));
  englishText(st.title).then((t) => { if (t && t !== st.title && token === renderToken) P.setTitle(t); });
  window.__playerLeave = () => { try { save(); } catch { } document.removeEventListener('visibilitychange', onHide); window.removeEventListener('pagehide', save); try { P.destroy(); } catch { } };
  P.el.focus({ preventScroll: true });
  // ---- continue watching: remember where you stopped, resume next time
  const epLabel = tc ? (tc.tv ? 'S' + tc.season + '·E' + tc.episode + (tc.epTitle && !genericEp.test(tc.epTitle) ? ' · ' + tc.epTitle : '') : '') : (curEp ? curEp.name : '');
  const pbody = (pos, dur, extra) => Object.assign({ ext: tc ? 'title' : st.ext, url: tc ? tc.key : (st.url || ''), data: tc ? tc.pkey : st.data, title: st.seriesTitle || st.title, epName: epLabel,
    poster: st.poster || '', state: JSON.stringify(st), position: pos, duration: dur }, extra || {});
  let resumeAt = 0, resumed = false, lastSaved = 0, finished = false;
  function save() {
    const d = video.duration;
    if (finished || !isFinite(d) || d < 60 || !video.currentTime) return;
    bg('/api/progress', pbody(video.currentTime, d));
  }
  const onHide = () => { if (document.visibilityState === 'hidden') save(); };
  video.addEventListener('loadedmetadata', () => {
    if (resumed) return; resumed = true;
    if (resumeAt > 5 && isFinite(video.duration) && resumeAt < video.duration - 20) { try { video.currentTime = resumeAt; toast('Resuming from ' + fmtTime(resumeAt), 'ok'); } catch { } }
  });
  let warmedNext = false;
  video.addEventListener('timeupdate', () => {
    if (Date.now() - lastSaved > 10000) { lastSaved = Date.now(); save(); }
    // halfway through an episode: start looking for the next one, so it starts at once
    if (!warmedNext && tc && tc.tv && tc.next && st.ext !== 'library' && video.duration > 300 && video.currentTime / video.duration > 0.45) {
      warmedNext = true; bg('/api/embeds/prewarm', { data: ['tv', tc.imdb || '', tc.tmdb || '', tc.next.season, tc.next.episode].join('|') });
    }
  });
  video.addEventListener('pause', save);
  video.addEventListener('ended', () => {
    finished = true;
    if (nextEp && !tc) {
      const ns = Object.assign({}, st, { idx: st.idx + 1, data: nextEp.data, title: (st.seriesTitle || '') + ' — ' + nextEp.name });
      bg('/api/progress', pbody(0, 0, { data: nextEp.data, epName: nextEp.name, state: JSON.stringify(ns), keep: true }));
    } else { const d = video.duration || 1; bg('/api/progress', pbody(d, d)); }
  });
  document.addEventListener('visibilitychange', onHide);
  window.addEventListener('pagehide', save);
  // ---- find the streams (and any captions the extension supplies) + saved position, in parallel
  const q = new URLSearchParams({ ext: st.ext, data: st.data, title: st.title || '', poster: st.poster || '', url: st.url || '' });
  if (st.ext !== 'library') {   // tell the video cache what this is, so the Watched page can show its title and poster
    const pst = (st.poster || (tc && tc.poster) || ''); const cm = { title: (tc && tc.title) || st.seriesTitle || st.title || '', year: (tc && tc.year) || st.year || '', poster: pst.length < 1500 ? pst : '', imdb: (tc && tc.imdb) || '',
      type: tc ? (tc.tv ? 'tv' : 'movie') : (multiEp ? 'tv' : 'movie'), season: tc ? (tc.tv ? tc.season : 0) : (multiEp && curEp ? (curEp.season || 1) : 0), episode: tc ? (tc.tv ? tc.episode : 0) : (multiEp && curEp ? (curEp.episode || st.idx + 1) : 0), epTitle: tc ? (tc.epTitle || '') : (curEp ? curEp.name : '') };
    if (cm.title) q.set('cm', JSON.stringify(cm));
  }
  const isEmbed = String(st.ext).startsWith('embed:') && tc && tc.embedUrl;
  let statusTimer = 0, pollTimer = 0;
  const isAuto = st.ext === 'embed:auto';
  if (isEmbed) {   // finding the real stream takes a while: say what is happening (and which servers are being asked)
    const me = (tc.srcs || []).find(x => x.id === st.ext);
    const label = me ? me.label : 'the server', t0 = Date.now();
    let detail = '';
    const say = () => P.status && P.status('Finding the stream' + (isAuto ? '' : ' on ' + label) + '… ' + Math.round((Date.now() - t0) / 1000) + ' s' + (detail ? ' · ' + detail : ''));
    const poll = async () => {
      const r = await bg('/api/embeds/progress?data=' + encodeURIComponent(st.data)); if (!r || !r.servers || !r.servers.length) return;
      const trying = r.servers.filter(x => x.state === 'trying').map(x => x.name), failed = r.servers.filter(x => x.state === 'failed').length;
      detail = (trying.length ? 'asking ' + trying.join(' + ') : '') + (failed ? (trying.length ? ', ' : '') + failed + ' had nothing' : '');
    };
    say(); statusTimer = setInterval(say, 1000); if (isAuto) pollTimer = setInterval(poll, 1500);
  }
  const [linksRes, prev] = await Promise.all([
    api('/api/links?' + q.toString()).then((r) => ({ r }), (e) => ({ e })),
    bg('/api/progress/get?' + new URLSearchParams({ ext: tc ? 'title' : st.ext, url: tc ? tc.key : (st.url || ''), data: tc ? tc.pkey : st.data }).toString())
  ]);
  clearInterval(statusTimer); clearInterval(pollTimer); if (P.status) P.status('');
  if (token !== renderToken) return;
  if (linksRes.e) {
    if (isEmbed && isAuto) {   // every server was asked already: only the server's own page is left
      SS.set('embed', { url: tc.embedUrl, title: st.title, tctx: tc }); toast(linksRes.e.message + ' Showing a server\u2019s own page instead.', 'err'); location.replace('#/embed'); return;
    }
    if (isEmbed) {   // this server has nothing: quietly try the next embed server (best one first), then the server's own page
      const tried = (tc.triedEmbeds || []).concat(st.ext);
      const good = LS.get('embedGood', ''), RANK = ['2embed', 'vidsrcsh', 'vidsrcto', 'multiembed', 'autoembed', 'vidlink'];
      const rest = (tc.srcs || []).filter(x => x.kind === 'embed' && !tried.includes(x.id)).sort((a, b) => (b.id === good) - (a.id === good) || RANK.indexOf(a.id.slice(6)) - RANK.indexOf(b.id.slice(6)));
      if (rest.length && tried.length < 4 && typeof startPlayback === 'function') {
        toast(linksRes.e.message.split('. ')[0] + '. Trying ' + rest[0].label + '…', 'err');
        try { await startPlayback(Object.assign({}, tc, { triedEmbeds: tried }), rest[0]); return; } catch { }
      }
      SS.set('embed', { url: tc.embedUrl, title: st.title, tctx: tc }); toast(linksRes.e.message + ' Showing the server\u2019s own page instead.', 'err'); location.replace('#/embed'); return;
    }
    P.showError(linksRes.e.message); return;
  }
  if (isEmbed) LS.set('embedGood', isAuto ? (linksRes.r.provider || '') : st.ext);
  if (prev && prev.positionMs > 5000) resumeAt = prev.positionMs / 1000;
  P.setSources(linksRes.r.links, linksRes.r.subtitles || []);
};
/** Plain-text request with the PIN header (used for subtitle files). */
async function apiText(path) {
  for (let attempt = 0; attempt < 3; attempt++) {
    let r;
    try { r = await fetch(path, { headers: PIN ? { 'X-PIN': PIN } : {} }); } catch { throw new Error('Cannot reach REFA3Y'); }
    if (r.status === 401) { PIN = ''; SS.del('pin'); await askPin(attempt ? 'PIN was not accepted.' : ''); continue; }
    const text = await r.text();
    if (!r.ok) { let m = ''; try { m = JSON.parse(text).error; } catch { } throw new Error(m || ('HTTP ' + r.status)); }
    return text;
  }
  throw new Error('PIN required');
}
function destroyHls() { if (window.__hls) { try { window.__hls.destroy(); } catch { } window.__hls = null; } }

pages.extensions = async function (_p, token) {
  setView(loading('Loading extensions…'));
  let exts;
  try { exts = (await api('/api/extensions')).extensions; } catch (e) { setView(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  let hideApk = LS.get('hideApk', true), q = '', limit = 150;
  const list = h('div', { class: 'list' });
  const info = h('div', { class: 'muted small' });
  const draw = () => {
    const f = exts.filter(e => (!hideApk || e.supported) && (!q || (e.name + ' ' + e.language + ' ' + e.types.join(' ')).toLowerCase().includes(q)));
    const hidden = hideApk ? exts.filter(e => !e.supported).length : 0;
    info.textContent = `${f.length} shown` + (hidden ? ` · ${hidden} unsupported entries hidden` : '');
    const nodes = f.slice(0, limit).map(extRow);
    if (f.length > limit) nodes.push(h('button', { onclick: () => { limit += 200; draw(); } }, `Show more (${f.length - limit} left)`));
    if (!f.length) nodes.push(h('div', { class: 'empty' }, exts.length ? 'Nothing to show with these settings.' : 'No extensions yet. Add or refresh a repository.'));
    list.replaceChildren(...nodes);
  };
  function extRow(e) {
    const sw = h('input', { type: 'checkbox', checked: e.enabled, disabled: !e.supported, 'aria-label': 'Enable ' + e.name });
    sw.addEventListener('change', async () => {
      try { await post('/api/extensions/toggle', { id: e.id, enabled: sw.checked }); e.enabled = sw.checked; row.classList.toggle('off', !e.enabled); loadFooter(); }
      catch (err) { sw.checked = !sw.checked; toast(err.message, 'err'); }
    });
    const reload = h('button', { disabled: !e.supported, onclick: async (ev) => {
      const b = ev.currentTarget; b.disabled = true; b.textContent = 'Reloading…';
      try { const r = await post('/api/extensions/reload', { id: e.id }); toast('Reloaded ' + e.name, 'ok'); }
      catch (err) { toast(e.name + ': ' + err.message, 'err'); }
      b.disabled = false; b.textContent = 'Reload';
    } }, 'Reload');
    const badges = [e.builtin ? h('span', { class: 'badge good' }, 'built-in') : null,
      e.isJs ? h('span', { class: 'badge blue' }, 'JavaScript') : e.supported ? h('span', { class: 'badge warn' }, 'Android plugin (.cs3) · experimental') : h('span', { class: 'badge bad' }, 'Not supported'),
      h('span', { class: 'badge' }, e.language), e.tvTypes.concat(e.types).filter((x, i, a) => a.indexOf(x) === i).slice(0, 4).map(t => h('span', { class: 'badge' }, t))];
    const row = h('div', { class: 'item' + (e.enabled ? '' : ' off') },
      h('div', { class: 'main' }, h('div', { class: 'name', dir: 'auto' }, e.name), h('div', null, badges),
        e.description ? h('div', { class: 'desc', dir: 'auto' }, e.description.length > 140 ? e.description.slice(0, 140) + '…' : e.description) : null,
        e.repoName ? h('div', { class: 'url' }, 'from ' + e.repoName) : null),
      e.supported ? reload : null,
      h('label', { class: 'switch', title: e.supported ? 'Enable / disable' : 'Not supported' }, sw, h('i')));
    return row;
  }
  const search = h('input', { type: 'search', placeholder: 'Filter by name or language…', class: 'grow', 'aria-label': 'Filter extensions' });
  search.addEventListener('input', () => { q = search.value.trim().toLowerCase(); limit = 150; draw(); });
  const cb = h('input', { type: 'checkbox', checked: hideApk });
  cb.addEventListener('change', () => { hideApk = cb.checked; LS.set('hideApk', hideApk); draw(); });
  const reloadAll = h('button', { onclick: async () => { try { await post('/api/extensions/reload-all'); toast('All extensions will reload fresh on next use', 'ok'); } catch (e) { toast(e.message, 'err'); } } }, '↻ Reload all');
  setView(h('div', { class: 'x-head' }, h('h1', null, 'Extensions'), h('button', { class: 'pill red', type: 'button', onclick: () => openAddSource(() => route()) }, '+ Add Repo')),
    h('p', { class: 'muted' }, 'JavaScript extensions and Android plugins (.cs3, experimental DEX bridge) can run on the PC. Android plugins start switched off.'),
    h('div', { class: 'row' }, search, h('label', { class: 'row small' }, cb, ' Hide unsupported entries'), reloadAll),
    info, h('div', { style: 'height:10px' }), list);
  draw();
};

pages.repos = async function (_p, token) {
  setView(loading('Loading repositories…'));
  const msg = h('div', { class: 'msg small' });
  const list = h('div', { class: 'list' });
  async function refreshList() {
    let repos;
    try { repos = (await api('/api/repos')).repos; } catch (e) { list.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
    let addons = []; try { addons = (await api('/api/addons')).addons; } catch { }
    list.replaceChildren(...repos.map(repoRow), ...addons.map(a => addonRow(a, refreshList)), ...(repos.length || addons.length ? [] : [h('div', { class: 'empty' }, 'No repositories. Paste a repository URL above.')]));
  }
  function repoRow(r) {
    const refreshBtn = h('button', { onclick: async (ev) => {
      const b = ev.currentTarget; b.disabled = true; b.textContent = 'Refreshing…';
      try { const res = (await post('/api/repos/refresh', { id: r.id })).results[0]; res.ok ? toast(`${r.name}: ${res.count} entries (${res.jsCount} JavaScript, ${res.dexCount || 0} Android plugins)`, 'ok') : toast(`${r.name}: ${res.error}`, 'err'); }
      catch (e) { toast(e.message, 'err'); }
      await refreshList(); loadFooter();
    } }, '↻ Refresh');
    const sw = h('input', { type: 'checkbox', checked: r.enabled, 'aria-label': 'Enable ' + r.name });
    sw.addEventListener('change', async () => { try { await post('/api/repos/toggle', { id: r.id, enabled: sw.checked }); toast(sw.checked ? 'Repository enabled' : 'Repository disabled', 'ok'); loadFooter(); } catch (e) { sw.checked = !sw.checked; toast(e.message, 'err'); } });
    const rm = h('button', { class: 'danger', onclick: async () => {
      if (!confirm(`Remove "${r.name}" and its ${r.extensionCount} extensions?`)) return;
      try { await post('/api/repos/remove', { id: r.id }); toast('Removed', 'ok'); } catch (e) { toast(e.message, 'err'); }
      await refreshList(); loadFooter();
    } }, 'Remove');
    return h('div', { class: 'item' + (r.enabled ? '' : ' off') },
      h('div', { class: 'main' }, h('div', { class: 'name', dir: 'auto' }, r.name, h('span', { class: 'badge-s' }, 'REPO')),
        h('div', { class: 'desc' }, `${r.extensionCount} extensions · ${r.jsCount} JavaScript · ${r.dexCount || 0} Android plugins · updated ${ago(r.lastUpdated)}`),
        h('div', { class: 'url' }, r.url),
        r.lastError ? h('div', { class: 'err small' }, '⚠️ ' + r.lastError) : null,
        r.lastError && /404/.test(r.lastError) ? h('div', { class: 'muted small' }, 'This address no longer exists. The repository was moved or deleted — remove it, or add its new URL.') : null,
        !r.lastError && r.lastUpdated && r.extensionCount > 0 && r.jsCount === 0 && r.dexCount > 0 ? h('div', { class: 'muted small' }, 'ℹ️ Android plugins (.cs3) run through the experimental DEX bridge. Open Extensions and switch on the ones you want.') : null),
      refreshBtn, rm, h('label', { class: 'switch', title: 'Enable / disable' }, sw, h('i')));
  }
  const input = h('input', { type: 'url', class: 'grow', placeholder: 'https://…/plugins.json  (repository)  or  https://…/manifest.json  (Stremio addon)', 'aria-label': 'Repository or addon URL' });
  const addBtn = h('button', { class: 'primary', onclick: async () => {
    const url = input.value.trim(); if (!url) { msg.className = 'msg small err'; msg.textContent = 'Paste a repository URL first.'; return; }
    addBtn.disabled = true; msg.className = 'msg small muted'; msg.textContent = 'Checking the repository…';
    try { const r = await post('/api/sources/add', { url }); if (r.kind === 'addon') { msg.className = 'msg small ok'; msg.textContent = `✔ Added Stremio addon "${r.name}". It is used as a server on every title page.`; input.value = ''; await refreshList(); return; } if (r.jsCount > 0 || r.dexCount > 0) { msg.className = 'msg small ok'; msg.textContent = `✔ Added "${r.name}" — ${r.count} extensions (${r.jsCount} JavaScript, ${r.dexCount || 0} Android plugins). ` + (r.dexCount > 0 ? 'Android plugins start switched off: open Extensions and switch on the ones you want to try.' : ''); } else { msg.className = 'msg small warn'; msg.textContent = `⚠️ Added "${r.name}", but none of its ${r.count} entries are runnable (not .js or .cs3).`; } input.value = ''; await refreshList(); loadFooter(); }
    catch (e) { msg.className = 'msg small err'; msg.textContent = '✖ ' + e.message; }
    addBtn.disabled = false;
  } }, 'Add repository');
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') addBtn.click(); });
  const all = h('button', { onclick: async (ev) => {
    const b = ev.currentTarget; b.disabled = true; b.textContent = 'Refreshing all…';
    try { const rs = (await post('/api/repos/refresh')).results; const ok = rs.filter(x => x.ok).length; toast(`${ok} of ${rs.length} repositories refreshed`, ok === rs.length ? 'ok' : 'err'); } catch (e) { toast(e.message, 'err'); }
    b.disabled = false; b.textContent = '↻ Refresh all'; await refreshList(); loadFooter();
  } }, '↻ Refresh all');
  if (token !== renderToken) return;
  setView(h('div', { class: 'row' }, h('h1', { class: 'grow' }, 'Repositories'), all, h('button', { class: 'pill red', type: 'button', onclick: () => openAddSource(() => route()) }, '+ Add Repo')),
    h('p', { class: 'muted' }, 'A repository is a list of extensions. Most CloudStream repositories contain Android plugins (.cs3). REFA3Y runs them through an experimental DEX bridge: they start switched off, and you turn on the ones you want in Extensions. Plugins that need Android-only features (WebView, app screens) show an error instead.'),
    h('div', { class: 'panel' }, h('div', { class: 'row' }, input, addBtn), msg), list);
  await refreshList();
};

pages.history = async function (_p, token) {
  setView(loading('Loading history…'));
  let rows;
  try { rows = (await api('/api/history?limit=200')).history; } catch (e) { setView(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const icon = { search: '🔎', view: '👁️', play: '▶️' };
  const clear = h('button', { class: 'danger', onclick: async () => { if (!confirm('Clear all history?')) return; try { await post('/api/history/clear'); toast('History cleared', 'ok'); route(); } catch (e) { toast(e.message, 'err'); } } }, 'Clear history');
  const items = rows.map(r => {
    const body = h('div', { class: 'main' }, h('div', { class: 'name', dir: 'auto' }, r.title),
      h('div', { class: 'desc' }, [r.kind === 'search' ? 'Search' : r.kind === 'view' ? 'Viewed' : 'Played', ago(r.createdAt)].filter(Boolean).join(' · ')));
    const lead = h('span', { style: 'font-size:1.3rem' }, icon[r.kind] || '•');
    if (r.kind === 'search') return h('a', { class: 'item', href: hashOf('search', { q: r.title }), style: 'color:inherit' }, lead, body);
    if (r.extInternal && r.url) return h('a', { class: 'item', href: hashOf('details', { ext: r.extInternal, url: r.url }), style: 'color:inherit' }, lead, body);
    return h('div', { class: 'item' }, lead, body);
  });
  setView(h('div', { class: 'row' }, h('h1', { class: 'grow' }, 'History'), rows.length ? clear : null),
    items.length ? h('div', { class: 'list' }, items) : h('div', { class: 'empty' }, 'Nothing here yet. Searches, titles you open and things you play will show up.'));
};

/** Settings: the highest picture quality this device plays (kept per browser; the player reads the same setting). */
function qualityPanel() {
  const choices = [['Auto', 'auto'], ['1080p', '1080'], ['720p', '720'], ['480p', '480']];
  const current = () => { const v = String(LS.get('cs.maxq', 'auto')); return ['auto', '1080', '720', '480'].includes(v) ? v : 'auto'; };
  const box = h('div', { class: 'panel' });
  const paint = () => {
    const cur = current();
    box.replaceChildren(h('h2', null, '🎞 Playback quality'),
      h('div', { class: 't-label' }, 'HIGHEST QUALITY ON THIS DEVICE'),
      h('div', { class: 'segs' }, choices.map(([lab, val]) => h('button', { type: 'button', class: 'seg' + (val === cur ? ' on' : ''), onclick: () => { LS.set('cs.maxq', val); toast(val === 'auto' ? 'Quality: automatic' : 'Quality up to ' + val + 'p', 'ok'); paint(); } }, lab))),
      h('p', { class: 'muted small' }, 'Automatic plays the best quality the connection allows. A lower limit uses less data and helps on slow connections. You can also change it while watching, in the player’s settings panel.'));
  };
  paint();
  return box;
}

pages.settings = async function (_p, token) {
  setView(loading());
  let s, st;
  try { s = await api('/api/settings'); st = await loadStatus(); } catch (e) { setView(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const copy = h('button', { onclick: async () => {
    try { await navigator.clipboard.writeText(s.lanUrl); toast('Copied ' + s.lanUrl, 'ok'); }
    catch { const r = document.createRange(); r.selectNodeContents(lan); const sel = getSelection(); sel.removeAllRanges(); sel.addRange(r); toast('Press Ctrl+C to copy'); }
  } }, '📋 Copy');
  const lan = h('div', { class: 'biglan' }, s.lanUrl);
  const pin = h('input', { type: 'password', placeholder: s.pinRequired ? 'New PIN (leave empty to remove)' : 'Choose a PIN', autocomplete: 'new-password' });
  const pinMsg = h('div', { class: 'msg small' });
  const savePin = h('button', { class: 'primary', onclick: async () => {
    const v = pin.value.trim();
    try { await post('/api/settings/pin', { pin: v }); if (v) { PIN = v; SS.set('pin', v); } else { PIN = ''; SS.del('pin'); } pinMsg.className = 'msg small ok'; pinMsg.textContent = v ? '✔ PIN saved. Other devices will be asked for it.' : '✔ PIN removed.'; pin.value = ''; loadFooter(); }
    catch (e) { pinMsg.className = 'msg small err'; pinMsg.textContent = e.message; }
  } }, 'Save PIN');
  const removePin = s.pinRequired ? h('button', { class: 'danger', onclick: async () => { try { await post('/api/settings/pin', { pin: '' }); PIN = ''; SS.del('pin'); toast('PIN removed', 'ok'); route(); } catch (e) { toast(e.message, 'err'); } } }, 'Remove PIN') : null;
  const tr = h('input', { type: 'checkbox', checked: wantEnglish() });
  tr.addEventListener('change', () => { LS.set('translate', tr.checked); toast(tr.checked ? 'Titles will be shown in English' : 'Original titles will be shown', 'ok'); });
  const pa = h('input', { type: 'checkbox', checked: s.proxyAll });
  pa.addEventListener('change', async () => { try { await post('/api/settings/proxy-all', { proxyAll: pa.checked }); toast(pa.checked ? 'All streams now go through this PC' : 'Streams play directly when possible', 'ok'); } catch (e) { pa.checked = !pa.checked; toast(e.message, 'err'); } });
  const nameIn = h('input', { type: 'text', class: 'grow', value: s.hostName || '', placeholder: s.computerName || 'cloudstream', maxlength: 40, 'aria-label': 'Name for the .local address' });
  const nameMsg = h('div', { class: 'msg small ' + (s.mdnsNote ? 'warn' : 'muted') },
    s.mdnsNote || (s.mdnsActive ? '✔ Announced on your network as ' + s.activeName + '.local' : 'Name announcement is not running on this PC — use the IP address.'));
  const saveName = h('button', { class: 'primary', onclick: async (ev) => {
    const b = ev.currentTarget; b.disabled = true; nameMsg.className = 'msg small muted'; nameMsg.textContent = 'Applying…';
    try { await post('/api/settings/hostname', { name: nameIn.value.trim() }); await sleep(4000); route(); }
    catch (e) { nameMsg.className = 'msg small err'; nameMsg.textContent = e.message; }
    b.disabled = false;
  } }, 'Use this name');
  const cacheEl = typeof cachePanel === 'function' ? cachePanel() : null;
  const jfEl = typeof jellyfinPanel === 'function' ? jellyfinPanel() : null;
  setView(h('h1', null, 'Settings'),
    h('div', { class: 'panel' }, h('h2', null, '📱 Open REFA3Y on other devices'),
      h('p', { class: 'muted' }, 'On your phone, tablet or TV, connect to the same Wi-Fi and type this address into the browser:'),
      h('div', { class: 'row' }, lan, copy),
      s.hostUrl ? h('div', null,
        h('p', { class: 'muted', style: 'margin-bottom:2px' }, 'Or use a name (easier to remember — the IP can change):'),
        h('div', { class: 'biglan', style: 'font-size:clamp(1.1rem,3.5vw,1.6rem)' }, s.hostUrl),
        h('div', { class: 'row', style: 'margin-top:8px' }, nameIn, h('span', { class: 'muted' }, '.local'), saveName),
        nameMsg,
        h('p', { class: 'muted small' }, 'REFA3Y announces this name on your network itself, so it works even if Windows does not. Type any name you like (letters, numbers, dashes). Works on Windows 10/11, iPhone/iPad, Mac and most Android phones; some TVs and older devices cannot look up ".local" names — use the IP address there. To drop the ":port", start the app with CSPC_PORT=80.'),
        h('details', { class: 'small muted' }, h('summary', null, 'The name does not open on this PC?'),
          h('ul', null,
            h('li', null, 'Set your network to ', h('b', null, 'Private'), ' (Windows Settings → Network & Internet → Wi-Fi/Ethernet → Network profile) and allow Java through the firewall for Private networks.'),
            h('li', null, 'On this PC you can always use ', h('b', null, s.localUrl), '.'),
            h('li', null, 'Guaranteed on this PC: open Notepad ', h('b', null, 'as administrator'), ', open C:\\Windows\\System32\\drivers\\etc\\hosts and add the line ', h('code', null, '127.0.0.1 ' + s.activeName + '.local'), '. (Other devices still use the name from the network.)'),
            h('li', null, 'Your computer\'s real name is ', h('b', null, s.computerName), ' (run ', h('code', null, 'hostname'), ' in a command prompt to check).')))) : null,
      h('p', { class: 'muted small' }, 'On this PC you can also use ' + s.localUrl),
      h('h3', null, 'If it doesn\'t open on the other device'),
      h('ul', null,
        h('li', null, 'Windows Firewall: when asked, allow "Java" (OpenJDK Platform binary) on ', h('b', null, 'Private networks'), '. You can also add an inbound rule for TCP port ' + st.port + '.'),
        h('li', null, 'Both devices must be on the ', h('b', null, 'same Wi-Fi / router'), '.'),
        h('li', null, 'Guest Wi-Fi networks and some routers isolate devices ("AP/client isolation") — turn that off or use the main network.'),
        h('li', null, 'Set the Wi-Fi network to "Private" in Windows network settings.'),
        h('li', null, 'If the address above looks wrong (e.g. a VPN or virtual adapter), use the IP shown by ipconfig for your Wi-Fi adapter with port ' + st.port + '.'))),
    h('div', { class: 'panel' }, h('h2', null, '🔒 PIN'),
      h('p', { class: 'muted' }, s.pinRequired ? 'A PIN is set. Devices must enter it once per browser session.' : 'Optional. Anyone on your network can use this site unless you set a PIN.'),
      h('div', { class: 'row' }, pin, savePin, removePin), pinMsg),
    h('div', { class: 'panel' }, h('h2', null, '🌐 Language'),
      h('label', { class: 'row' }, tr, ' Show titles, descriptions and episode names in English'),
      h('p', { class: 'muted small' }, 'Titles from Arabic sources are translated automatically (needs internet on this PC). Subtitles are never changed.')),
    h('div', { class: 'panel' }, h('h2', null, '🔁 Streaming'),
      h('label', { class: 'row' }, pa, ' Route all streams through this PC\'s proxy'),
      h('p', { class: 'muted small' }, 'Streams that need special headers and HLS (.m3u8) playlists always go through the proxy. Turn this on if some videos refuse to play on your phone or TV (for example because of CORS or http/https mixing).')),
    qualityPanel(), jfEl, cacheEl);
};

// ---------------------------------------------------------------- router
function route() {
  if (window.__playerLeave) { try { window.__playerLeave(); } catch { } window.__playerLeave = null; }
  renderToken++;
  const token = renderToken;
  const raw = location.hash.replace(/^#\/?/, '') || 'apps';
  const [name, query] = raw.split('?');
  const page = pages[name] ? name : 'apps';
  if (page !== 'player') destroyHls();
  const qs0 = new URLSearchParams(query || '');
  const navKey = page === 'browse' ? 'browse-' + (qs0.get('type') === 'tv' ? 'tv' : 'movies') : page === 'collection' ? 'collections' : page === 'libitem' ? 'library' : (page === 'details' || page === 'player' || page === 'find' || page === 'title' || page === 'embed' || page === 'anime' || page === 'arabic' || page === 'recent') ? 'home' : page;
  document.body.dataset.page = page;
  document.querySelectorAll('#nav a').forEach(a => a.classList.toggle('active', a.dataset.r === navKey));
  window.scrollTo(0, 0);
  Promise.resolve(pages[page](new URLSearchParams(query || ''), token)).catch(e => {
    console.error(e);
    if (!e.reported) reportError('ui', e);
    if (token === renderToken) setView(h('div', { class: 'empty' }, h('h2', null, 'Something went wrong'), h('p', { class: 'err' }, e.message || String(e))));
  });
}
let NAV = 0;   // in-app navigations so far (0 = page was opened/reloaded directly)
window.addEventListener('hashchange', () => { NAV++; });
window.addEventListener('hashchange', route);
window.addEventListener('DOMContentLoaded', () => { loadFooter(); route(); });
if (document.readyState !== 'loading') { loadFooter(); route(); }
