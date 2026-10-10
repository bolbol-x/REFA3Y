/* CloudStreamPC web UI - vanilla JS, no build step. */
'use strict';

// ---------------------------------------------------------------- tiny helpers
const view = document.getElementById('view');

/** Hyperscript-style element builder. Text is always inserted as text (never HTML) so extension data can't inject markup. */
function h(tag, props, ...kids) {
  const el = document.createElement(tag);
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
      } catch (e) { msg.textContent = 'Could not reach the PC. Is CloudStreamPC still running?'; }
    };
    input.addEventListener('keydown', (e) => { if (e.key === 'Enter') submit(); });
    bg.append(h('div', { class: 'modal' },
      h('h2', null, '🔒 PIN required'),
      h('div', { class: 'muted small' }, 'This CloudStreamPC is protected. Enter the PIN you set in Settings.'),
      input, msg, h('div', { class: 'row' }, h('button', { class: 'primary', onclick: submit }, 'Unlock'))));
    document.getElementById('modal-root').append(bg);
    setTimeout(() => input.focus(), 50);
  });
  return pinPrompt;
}

async function api(path, opts) {
  opts = opts || {};
  for (let attempt = 0; attempt < 5; attempt++) {
    const headers = Object.assign({}, opts.body ? { 'Content-Type': 'application/json' } : {}, PIN ? { 'X-PIN': PIN } : {});
    let r;
    try { r = await fetch(path, Object.assign({}, opts, { headers })); }
    catch (e) { throw new Error('Cannot reach CloudStreamPC (is it still running on the PC?)'); }
    if (r.status === 401) { PIN = ''; SS.del('pin'); await askPin(attempt ? 'PIN was not accepted.' : ''); continue; }
    let data;
    try { data = await r.json(); } catch { throw new Error('The PC sent an unexpected reply (HTTP ' + r.status + ')'); }
    if (!r.ok || data.ok === false) throw new Error(data.error || ('Request failed (HTTP ' + r.status + ')'));
    return data;
  }
  throw new Error('PIN required');
}
const post = (path, body) => api(path, { method: 'POST', body: JSON.stringify(body || {}) });

let STATUS = null;
async function loadStatus() { try { STATUS = await fetch('/api/status').then(r => r.json()); } catch { } return STATUS; }
async function loadFooter() {
  const s = await loadStatus();
  const f = document.getElementById('footer');
  if (!s) { f.textContent = 'CloudStreamPC — cannot reach the PC'; return; }
  f.textContent = `${s.app} v${s.version} · ${s.repos} repositories · ${s.extensions.total} extensions (${s.extensions.runnable} JavaScript, ${s.extensions.enabledRunnable} enabled) · ${s.lanUrl}`;
}

// ---------------------------------------------------------------- shared UI pieces
const FILTERS = [['all', 'All'], ['movies', 'Movies'], ['tv', 'TV Series'], ['anime', 'Anime'], ['arabic', 'Arabic'], ['hindi', 'Hindi']];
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
  const sub = [item.type, item.year].filter(Boolean).join(' · ');
  return h('a', { class: 'card', href: hashOf('details', { ext, url: item.url }), title: item.name },
    poster, h('div', { class: 't', dir: 'auto' }, item.name), sub ? h('div', { class: 's' }, sub) : null);
}
const emptyNoExtensions = () => h('div', { class: 'empty' },
  h('h2', null, 'No extensions are switched on yet'),
  h('p', null, 'Extensions are what find movies and shows. Turn one on in ', h('a', { href: '#/extensions' }, 'Extensions'),
    ' or add more from ', h('a', { href: '#/repos' }, 'Repositories'), '.'));

// ---------------------------------------------------------------- pages
let renderToken = 0;
const pages = {};

pages.home = async function (_p, token) {
  const filter = getFilter();
  const s = STATUS || await loadStatus();
  const banner = s ? h('div', { class: 'banner' }, '📱 Open on other devices: ', h('code', null, s.lanUrl),
    h('a', { href: '#/settings', class: 'small' }, 'Not working?')) : null;
  const holder = h('div', null, loading('Asking your extensions what\'s new…'));
  setView(banner, chips(filter, () => route()), holder);
  let data;
  try { data = await api('/api/home?filter=' + encodeURIComponent(filter) + (pages.home.force ? '&refresh=1' : '')); }
  catch (e) { if (token !== renderToken) return; holder.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
  pages.home.force = false;
  if (token !== renderToken) return;
  const ok = data.providers.filter(p => !p.error), bad = data.providers.filter(p => p.error);
  const out = [];
  if (!data.providers.length) {
    out.push(filter === 'all' ? emptyNoExtensions()
      : h('div', { class: 'empty' }, h('h2', null, 'Nothing matches this filter'), h('p', null, 'None of your enabled extensions are tagged for "' + filter + '". Try ', h('a', { href: '#', onclick: (e) => { e.preventDefault(); LS.set('filter', 'all'); route(); } }, 'All'), '.')));
  }
  for (const p of ok) {
    const secs = p.sections || [];
    out.push(h('section', { class: 'provider' },
      h('h2', null, p.provider, ' ', h('span', { class: 'badge' }, p.language)),
      secs.length ? secs.map(sec => h('div', { class: 'sect' },
        h('h3', { dir: 'auto' }, sec.title),
        h('div', { class: 'hrow' }, sec.items.map(i => card(i, p.internalName)))))
        : h('div', { class: 'muted small' }, 'This extension returned nothing for the home page.')));
  }
  if (bad.length) out.push(h('div', { class: 'failed' }, '⚠️ Couldn\'t load: ',
    bad.map((p, i) => h('span', { title: p.error }, (i ? ', ' : '') + p.provider + ' (' + p.error.slice(0, 80) + ')'))));
  out.push(h('div', { class: 'row', style: 'margin-top:14px' }, h('button', { onclick: () => { pages.home.force = true; route(); } }, '↻ Refresh home')));
  holder.replaceChildren(...out);
};

pages.search = async function (p, token) {
  const filter = getFilter();
  const q = p.get('q') || '';
  const input = h('input', { type: 'search', class: 'grow', placeholder: 'Search movies and shows…', value: q, 'aria-label': 'Search', enterkeyhint: 'search' });
  const go = () => { const v = input.value.trim(); if (v) location.hash = hashOf('search', { q: v }); else toast('Type something to search for'); };
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') go(); });
  const holder = h('div');
  setView(h('div', { class: 'row' }, input, h('button', { class: 'primary', onclick: go }, 'Search')),
    chips(filter, () => route()), holder);
  if (!q) { holder.append(h('div', { class: 'empty' }, 'Type a title above and press Enter. Every enabled extension is searched at once.')); input.focus(); return; }
  holder.append(loading('Searching all extensions for "' + q + '"…'));
  let data;
  try { data = await api('/api/search?q=' + encodeURIComponent(q) + '&filter=' + encodeURIComponent(filter)); }
  catch (e) { if (token !== renderToken) return; holder.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const out = [];
  if (!data.providers.length) out.push(emptyNoExtensions());
  const bad = data.providers.filter(x => x.error);
  const good = data.providers.filter(x => !x.error);
  let total = 0;
  for (const g of good) {
    total += g.items.length;
    out.push(h('section', { class: 'provider' },
      h('h2', null, g.provider, ' ', h('span', { class: 'badge blue' }, g.items.length + (g.items.length === 1 ? ' result' : ' results'))),
      g.items.length ? h('div', { class: 'grid' }, g.items.map(i => card(i, g.internalName))) : h('div', { class: 'muted small' }, 'No matches here.')));
  }
  if (good.length && !total) out.unshift(h('div', { class: 'empty' }, h('h2', null, 'No results for "' + q + '"'), h('p', null, 'Try a shorter title or a different spelling.')));
  if (bad.length) out.push(h('div', { class: 'failed' }, '⚠️ These extensions had a problem: ',
    bad.map((g, i) => h('span', { title: g.error }, (i ? '; ' : '') + g.provider + ' — ' + g.error.slice(0, 90)))));
  holder.replaceChildren(...out);
};

pages.details = async function (p, token) {
  const ext = p.get('ext'), url = p.get('url');
  if (!ext || !url) { setView(h('div', { class: 'empty' }, 'Nothing selected. ', h('a', { href: '#/home' }, 'Go home'))); return; }
  setView(loading('Loading details…'));
  let d;
  try { d = (await api('/api/load?ext=' + encodeURIComponent(ext) + '&url=' + encodeURIComponent(url))).details; }
  catch (e) { if (token !== renderToken) return; setView(h('div', { class: 'empty' }, h('h2', null, 'Couldn\'t open this'), h('p', { class: 'err' }, e.message), h('button', { onclick: () => history.back() }, '← Back'))); return; }
  if (token !== renderToken) return;
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(d.title) }, h('div', { class: 'ph', dir: 'auto' }, d.title));
  if (d.poster) { const img = h('img', { alt: '', referrerpolicy: 'no-referrer', src: d.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  const play = (ep, idx) => {
    SS.set('player', { ext, data: ep.data, title: d.title + (d.episodes.length > 1 ? ' — ' + ep.name : ''), poster: d.poster && d.poster.length < 3000 ? d.poster : '', url, back: location.hash, idx, episodes: d.episodes.map(e => ({ name: e.name, data: e.data })), seriesTitle: d.title });
    location.hash = '#/player';
  };
  const multi = d.episodes.length > 1;
  const eps = h('div', { class: 'eps' }, d.episodes.map((e, i) => h('button', { class: 'ep', onclick: () => play(e, i) },
    multi ? h('span', { class: 'n' }, e.season ? `S${e.season}·E${e.episode ?? i + 1}` : (e.episode ? 'E' + e.episode : '#' + (i + 1))) : h('span', { class: 'n' }, '▶'),
    h('span', { dir: 'auto' }, e.name), h('span', { class: 'play' }, 'Play ▶'))));
  setView(h('div', { class: 'row', style: 'margin-bottom:12px' }, h('button', { onclick: () => history.back() }, '← Back')),
    h('div', { class: 'details' }, poster, h('div', null,
      h('h1', { dir: 'auto' }, d.title),
      h('div', { class: 'muted' }, [d.type, d.year, d.provider].filter(Boolean).join(' · ')),
      h('p', { dir: 'auto' }, d.description || 'No description available.'),
      h('h2', null, multi ? 'Episodes' : 'Watch'), eps)));
};

pages.player = async function (_p, token) {
  const st = SS.get('player', null);
  if (!st) { setView(h('div', { class: 'empty' }, 'Nothing is playing. ', h('a', { href: '#/home' }, 'Pick something from Home'))); return; }
  const video = h('video', { controls: true, autoplay: true, playsinline: true });
  const errLine = h('div', { class: 'playerr', role: 'alert' });
  const qualityBox = h('div', { class: 'chips' });
  const title = h('h2', { dir: 'auto' }, st.title);
  const nav = h('div', { class: 'row', style: 'margin-bottom:10px' },
    h('button', { onclick: () => { destroyHls(); if (st.back) location.hash = st.back; else history.back(); } }, '← Back'));
  if (st.episodes && st.idx !== undefined && st.idx + 1 < st.episodes.length) {
    nav.append(h('button', {
      onclick: () => {
        const n = st.episodes[st.idx + 1];
        SS.set('player', Object.assign({}, st, { idx: st.idx + 1, data: n.data, title: (st.seriesTitle || '') + ' — ' + n.name }));
        route();
      }
    }, 'Next episode ⏭'));
  }
  setView(nav, h('div', { class: 'player-wrap' }, title, video, errLine, qualityBox));
  let links = [];
  try {
    const q = new URLSearchParams({ ext: st.ext, data: st.data, title: st.title || '', poster: st.poster || '', url: st.url || '' });
    const r = await api('/api/links?' + q.toString());
    links = r.links;
  } catch (e) { if (token === renderToken) errLine.textContent = '⚠️ ' + e.message; return; }
  if (token !== renderToken) return;
  if (!links.length) { errLine.textContent = '⚠️ This extension found no playable links for this item.'; return; }
  let cur = -1;
  const label = (l, i) => l.quality || l.name || ('Source ' + (i + 1));
  function renderChips() {
    qualityBox.replaceChildren(...(links.length > 1 ? links.map((l, i) =>
      h('button', { class: 'chip' + (i === cur ? ' on' : ''), onclick: () => startLink(i) }, label(l, i))) : []));
  }
  function startLink(i) {
    cur = i; errLine.textContent = ''; destroyHls(); renderChips();
    const l = links[i];
    const fail = (m) => { errLine.textContent = '⚠️ ' + m + (links.length > 1 ? ' — try another quality/source above.' : ''); };
    if (l.type === 'hls') {
      if (window.Hls && Hls.isSupported()) {
        const hls = new Hls({ maxBufferLength: 30 });
        window.__hls = hls;
        hls.on(Hls.Events.ERROR, (_e, data) => {
          if (!data.fatal) return;
          if (data.type === Hls.ErrorTypes.NETWORK_ERROR && (window.__hlsRetry = (window.__hlsRetry || 0) + 1) < 3) { hls.startLoad(); return; }
          if (data.type === Hls.ErrorTypes.MEDIA_ERROR && (window.__hlsMedia = (window.__hlsMedia || 0) + 1) < 3) { hls.recoverMediaError(); return; }
          fail('Playback failed (' + data.details + ')'); hls.destroy();
        });
        window.__hlsRetry = 0; window.__hlsMedia = 0;
        hls.loadSource(l.url); hls.attachMedia(video);
        hls.on(Hls.Events.MANIFEST_PARSED, () => video.play().catch(() => { }));
      } else if (video.canPlayType('application/vnd.apple.mpegurl')) { video.src = l.url; }
      else fail('This browser can\'t play HLS streams');
    } else if (l.type === 'dash') { fail('DASH (.mpd) streams are not supported by this player'); }
    else { video.src = l.url; video.load(); video.play().catch(() => { }); }
  }
  video.onerror = () => {
    const c = video.error;
    const why = c ? ({ 1: 'aborted', 2: 'network error', 3: 'the video could not be decoded', 4: 'this format/source is not supported' })[c.code] : 'unknown error';
    if (video.getAttribute('src')) errLine.textContent = '⚠️ Playback failed: ' + why + (links.length > 1 ? ' — try another quality/source above.' : '');
  };
  startLink(0);
};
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
    info.textContent = `${f.length} shown` + (hidden ? ` · ${hidden} Android APK entries hidden (these can't run here)` : '');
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
      e.isJs ? h('span', { class: 'badge blue' }, 'JavaScript') : h('span', { class: 'badge bad' }, 'Android APK — not supported'),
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
  setView(h('h1', null, 'Extensions'),
    h('p', { class: 'muted' }, 'Only JavaScript extensions can run on the PC. Android APK/.cs3 plugins are listed for reference but never executed.'),
    h('div', { class: 'row' }, search, h('label', { class: 'row small' }, cb, ' Hide unsupported Android APK entries'), reloadAll),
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
    list.replaceChildren(...repos.map(repoRow), ...(repos.length ? [] : [h('div', { class: 'empty' }, 'No repositories. Paste a repository URL above.')]));
  }
  function repoRow(r) {
    const refreshBtn = h('button', { onclick: async (ev) => {
      const b = ev.currentTarget; b.disabled = true; b.textContent = 'Refreshing…';
      try { const res = (await post('/api/repos/refresh', { id: r.id })).results[0]; res.ok ? toast(`${r.name}: ${res.count} entries (${res.jsCount} JavaScript)`, 'ok') : toast(`${r.name}: ${res.error}`, 'err'); }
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
      h('div', { class: 'main' }, h('div', { class: 'name', dir: 'auto' }, r.name),
        h('div', { class: 'desc' }, `${r.extensionCount} extensions · ${r.jsCount} JavaScript · updated ${ago(r.lastUpdated)}`),
        h('div', { class: 'url' }, r.url),
        r.lastError ? h('div', { class: 'err small' }, '⚠️ ' + r.lastError) : null),
      refreshBtn, rm, h('label', { class: 'switch', title: 'Enable / disable' }, sw, h('i')));
  }
  const input = h('input', { type: 'url', class: 'grow', placeholder: 'https://…/repo.json', 'aria-label': 'Repository URL' });
  const addBtn = h('button', { class: 'primary', onclick: async () => {
    const url = input.value.trim(); if (!url) { msg.className = 'msg small err'; msg.textContent = 'Paste a repository URL first.'; return; }
    addBtn.disabled = true; msg.className = 'msg small muted'; msg.textContent = 'Checking the repository…';
    try { const r = await post('/api/repos/add', { url }); msg.className = 'msg small ok'; msg.textContent = `✔ Added "${r.name}" — ${r.count} extensions (${r.jsCount} JavaScript).`; input.value = ''; await refreshList(); loadFooter(); }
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
  setView(h('div', { class: 'row' }, h('h1', { class: 'grow' }, 'Repositories'), all),
    h('p', { class: 'muted' }, 'A repository is a list of extensions. Refresh to fetch the latest list. Some repositories only contain Android plugins, which can\'t run here.'),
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
      h('div', { class: 'desc' }, [r.kind === 'search' ? 'Search' : r.kind === 'view' ? 'Viewed' : 'Played', r.extName, ago(r.createdAt)].filter(Boolean).join(' · ')));
    const lead = h('span', { style: 'font-size:1.3rem' }, icon[r.kind] || '•');
    if (r.kind === 'search') return h('a', { class: 'item', href: hashOf('search', { q: r.title }), style: 'color:inherit' }, lead, body);
    if (r.extInternal && r.url) return h('a', { class: 'item', href: hashOf('details', { ext: r.extInternal, url: r.url }), style: 'color:inherit' }, lead, body);
    return h('div', { class: 'item' }, lead, body);
  });
  setView(h('div', { class: 'row' }, h('h1', { class: 'grow' }, 'History'), rows.length ? clear : null),
    items.length ? h('div', { class: 'list' }, items) : h('div', { class: 'empty' }, 'Nothing here yet. Searches, titles you open and things you play will show up.'));
};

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
  const pa = h('input', { type: 'checkbox', checked: s.proxyAll });
  pa.addEventListener('change', async () => { try { await post('/api/settings/proxy-all', { proxyAll: pa.checked }); toast(pa.checked ? 'All streams now go through this PC' : 'Streams play directly when possible', 'ok'); } catch (e) { pa.checked = !pa.checked; toast(e.message, 'err'); } });
  setView(h('h1', null, 'Settings'),
    h('div', { class: 'panel' }, h('h2', null, '📱 Open CloudStreamPC on other devices'),
      h('p', { class: 'muted' }, 'On your phone, tablet or TV, connect to the same Wi-Fi and type this address into the browser:'),
      h('div', { class: 'row' }, lan, copy),
      h('p', { class: 'muted small' }, 'On this PC you can also use ' + s.localUrl),
      h('h3', null, 'If it doesn\'t open on the other device'),
      h('ul', null,
        h('li', null, 'Windows Firewall: when asked, allow "Java" (OpenJDK Platform binary) on ', h('b', null, 'Private networks'), '. You can also add an inbound rule for TCP port ' + st.port + '.'),
        h('li', null, 'Both devices must be on the ', h('b', null, 'same Wi-Fi / router'), '.'),
        h('li', null, 'Guest Wi-Fi networks and some routers isolate devices ("AP/client isolation") — turn that off or use the main network.'),
        h('li', null, 'Set the Wi-Fi network to "Private" in Windows network settings.'),
        h('li', null, 'If the address above looks wrong (e.g. a VPN or virtual adapter), use the IP shown by ipconfig for your Wi-Fi adapter with port ' + st.port + '.'))),
    h('div', { class: 'panel' }, h('h2', null, '🔒 PIN'),
      h('p', { class: 'muted' }, s.pinRequired ? 'A PIN is set. Devices must enter it once per browser session.' : 'Optional. Anyone on your network can use CloudStreamPC unless you set a PIN.'),
      h('div', { class: 'row' }, pin, savePin, removePin), pinMsg),
    h('div', { class: 'panel' }, h('h2', null, '🔁 Streaming'),
      h('label', { class: 'row' }, pa, ' Route all streams through this PC\'s proxy'),
      h('p', { class: 'muted small' }, 'Streams that need special headers and HLS (.m3u8) playlists always go through the proxy. Turn this on if some videos refuse to play on your phone or TV (for example because of CORS or http/https mixing).')));
};

// ---------------------------------------------------------------- router
function route() {
  renderToken++;
  const token = renderToken;
  const raw = location.hash.replace(/^#\/?/, '') || 'home';
  const [name, query] = raw.split('?');
  const page = pages[name] ? name : 'home';
  if (page !== 'player') destroyHls();
  document.querySelectorAll('#nav a').forEach(a => a.classList.toggle('active', a.dataset.r === page || (page === 'details' && a.dataset.r === 'home') || (page === 'player' && a.dataset.r === 'home')));
  window.scrollTo(0, 0);
  Promise.resolve(pages[page](new URLSearchParams(query || ''), token)).catch(e => {
    console.error(e);
    if (token === renderToken) setView(h('div', { class: 'empty' }, h('h2', null, 'Something went wrong'), h('p', { class: 'err' }, e.message || String(e))));
  });
}
window.addEventListener('hashchange', route);
window.addEventListener('DOMContentLoaded', () => { loadFooter(); route(); });
if (document.readyState !== 'loading') { loadFooter(); route(); }
