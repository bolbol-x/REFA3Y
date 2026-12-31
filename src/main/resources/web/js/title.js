/* REFA3Y title page: one page per movie / show, whatever extension it came from.
 * - Details (poster, backdrop, cast, seasons, episode pictures) come from Cinemeta (keyless Stremio metadata service).
 * - SERVER SOURCE chips: every enabled extension that has the title (found by searching them all), the embed servers
 *   (VidLink, VidSrc, MultiEmbed, AutoEmbed, 2Embed) and your Stremio addons. Pick one, press Play; switch servers later from the player.
 * Loaded after app.js and ui.js (shares their globals). */
'use strict';

// ---------------------------------------------------------------- embed servers (keyed by IMDb / TMDB id)
const EMBEDS = [
  { id: 'buzz', name: 'VidSrc Direct', sub: 'Instant', need: 'imdb', url: (c) => 'https://vidsrc.buzz/embed/' + (c.tv ? `tv/${c.tmdb || c.imdb}/${c.season}/${c.episode}` : `movie/${c.tmdb || c.imdb}`) },
  { id: '2embed', name: '2Embed Streamer', sub: 'Fast', need: 'imdb', url: (c) => c.tv ? `https://www.2embed.cc/embedtv/${c.imdb}&s=${c.season}&e=${c.episode}` : `https://www.2embed.cc/embed/${c.imdb}` },
  { id: 'vidsrcsh', name: 'VidSrc.sh', sub: 'Direct', need: 'imdb', url: (c) => c.tv ? `https://vidsrc.sh/embed/tv/${c.imdb}/${c.season}/${c.episode}` : `https://vidsrc.sh/embed/movie/${c.imdb}` },
  { id: 'multiembed', name: 'MultiEmbed', sub: 'Mirror', need: 'imdb', url: (c) => `https://multiembed.mov/?video_id=${c.imdb}` + (c.tv ? `&s=${c.season}&e=${c.episode}` : '') },
  { id: 'autoembed', name: 'AutoEmbed', sub: 'Cloud', need: 'tmdb', url: (c) => c.tv ? `https://player.autoembed.cc/embed/tv/${c.tmdb}/${c.season}/${c.episode}` : `https://player.autoembed.cc/embed/movie/${c.tmdb}` },
  { id: 'vidsrcto', name: 'VidSrc.to', sub: 'Mirror', need: 'imdb', url: (c) => c.tv ? `https://vidsrc.to/embed/tv/${c.imdb}/${c.season}/${c.episode}` : `https://vidsrc.to/embed/movie/${c.imdb}` },
  { id: 'vidlink', name: 'VidLink Pro', sub: 'HD', need: 'tmdb', url: (c) => c.tv ? `https://vidlink.pro/tv/${c.tmdb}/${c.season}/${c.episode}` : `https://vidlink.pro/movie/${c.tmdb}` }
];
const AUTO = { id: 'auto', name: 'Auto', sub: 'Fastest', need: 'imdb', url: (c) => EMBEDS[0].url(c) };   // asks the best servers at once, the first stream that works wins
const SRC_CATS = [
  { id: 'lib', label: 'My Library', sub: 'Your files' },
  { id: 'direct', label: '⚡ Fast Direct', sub: 'Native HLS Players' },
  { id: 'embed', label: '🌐 Third-Party Web Mirrors', sub: 'Backup Web Embeds' },
  { id: 'ext', label: 'Extension Sources', sub: 'CloudStream extensions' },
  { id: 'addon', label: 'Stremio Addons', sub: 'Addon streams' }
];
const srcCat = (s) => s.cat || (s.kind === 'lib' ? 'lib' : s.kind === 'ext' ? 'ext' : s.kind === 'addon' ? 'addon' : (s.id === 'embed:auto' || s.id === 'embed:buzz') ? 'direct' : 'embed');
const NICE_EXT = { UHDmoviesProvider: 'UHD Movies', FourKHDHub: '4KHDHub', Akwam: 'Akwam', archive: 'Internet Archive', demo: 'Demo' };
const niceExt = (e) => NICE_EXT[e.internalName] || String(e.name || e.internalName).replace(/Provider$/i, '').replace(/([a-z])([A-Z])/g, '$1 $2').trim();
const squash = (s) => Group.normalize(s).replace(/ /g, '');
const cleanQ = (s) => String(s || '').replace(/[:!*?"“”()\[\]]/g, ' ').replace(/\s+/g, ' ').trim();
const fmtDate = (s) => { const d = new Date(s); return isNaN(d) ? '' : d.toLocaleDateString('en-US', { month: 'short', day: 'numeric', year: 'numeric' }).toUpperCase(); };
const initials = (n) => String(n).split(/\s+/).filter(Boolean).slice(0, 2).map(w => w[0]).join('').toUpperCase();
const goto = (hash) => { if (location.hash === hash) route(); else location.hash = hash; };

let EXTLIST = null;
async function enabledExtensions() {
  if (!EXTLIST || Date.now() - EXTLIST.t > 60000) {
    const r = await api('/api/extensions');
    EXTLIST = { t: Date.now(), list: r.extensions.filter(e => e.enabled && e.supported) };
  }
  return EXTLIST.list;
}
/** Run fn over items with at most n in flight. */
async function pool(items, n, fn) {
  let i = 0;
  await Promise.all(Array.from({ length: Math.min(n, items.length) }, async () => { while (i < items.length) { const it = items[i++]; try { await fn(it); } catch { /* one source failing never stops the rest */ } } }));
}

// ---------------------------------------------------------------- finding the title on the extensions
/** Groups (from Group.groupItems) that are the wanted title. */
function matchGroups(groups, title, year, tv) {
  const want = squash(title); if (!want) return [];
  return groups.filter(g => {
    if (squash(g.title) !== want) return false;
    if (!tv) {
      if (g.kind === 'tv' && g.seasons && g.seasons.length) return false;
      if (year && g.year && Math.abs(g.year - year) > 1) return false;
      if (g.members.every(m => /\/series\//i.test(m.url))) return false;
    }
    return true;
  });
}
function membersOf(groups) {
  const seen = new Set(), out = [];
  for (const g of groups) for (const m of g.members) { const k = m.url; if (seen.has(k)) continue; seen.add(k); out.push({ url: m.url, season: m.season == null ? null : m.season, name: m.name, poster: m.poster && m.poster.length < 600 ? m.poster : '' }); }
  return out;
}
async function searchOneExt(e, title, year, tv) {
  const base = cleanQ(title.split(/[:–—]/)[0]);
  const queries = [cleanQ(title)]; if (base && base !== queries[0] && base.length > 3) queries.push(base);
  for (const q of queries) {
    const data = await api('/api/search?q=' + encodeURIComponent(q) + '&filter=all&ext=' + encodeURIComponent(e.internalName));
    const pr = (data.providers || [])[0]; if (!pr || pr.error) { if (pr && pr.error) throw new Error(pr.error); continue; }
    const entries = (pr.items || []).map((it, i) => ({ item: it, ext: e.internalName, rank: i }));
    const groups = Group.groupItems(entries);
    const hit = membersOf(matchGroups(groups, title, year, tv));
    if (hit.length) return hit;
  }
  return [];
}

// ---------------------------------------------------------------- turning a chosen server + episode into something playable
const lightSrc = (s) => ({ id: s.id, kind: s.kind, label: s.label, sub: s.sub, ext: s.ext, addon: s.addon, files: s.files, members: (s.members || []).slice(0, 24).map(m => ({ url: m.url, season: m.season })) });
async function resolveSource(ctx, src) {
  if (src.kind === 'embed') {
    const em = src.id === 'embed:auto' ? AUTO : EMBEDS.find(x => x.id === src.id.slice(6));
    if (!em) throw new Error('Unknown server');
    if (!ctx[em.need]) throw new Error(src.label + ' needs a ' + em.need.toUpperCase() + ' id, and none is known for this title.');
    // REFA3Y opens the server in a hidden browser, finds the real stream and plays it in its own player (the page stays as fallback).
    return { ext: 'embed:' + em.id, data: [ctx.tv ? 'tv' : 'movie', ctx.imdb || '', ctx.tmdb || '', ctx.season || 1, ctx.episode || 1].join('|'), url: '', embedUrl: em.url(ctx) };
  }
  if (src.kind === 'lib') {
    const fs = src.files || [];
    const f = ctx.tv ? fs.find(x => (x.season || 1) === ctx.season && x.episode === ctx.episode) : fs.slice().sort((a, b) => b.size - a.size)[0];
    if (!f) throw new Error('Your library does not have ' + (ctx.tv ? 'season ' + ctx.season + ', episode ' + ctx.episode : 'this movie') + '.');
    return { ext: 'library', data: f.id, url: '' };
  }
  if (src.kind === 'addon') {
    return { ext: 'stremio:' + src.addon, data: (ctx.tv ? 'series' : 'movie') + '|' + ctx.imdb + (ctx.tv ? ':' + ctx.season + ':' + ctx.episode : ''), url: ctx.imdb };
  }
  const ms = src.members || [];
  const cands = ctx.tv ? [...ms.filter(m => m.season === ctx.season), ...ms.filter(m => m.season == null), ...(ms.some(m => m.season === ctx.season) ? [] : [])] : ms.slice(0, 3);
  let last = null;
  for (const m of cands) {
    try {
      const d = await loadDetails(src.ext, m.url);
      let eps = d.episodes || [];
      if (ctx.tv) {
        if (m.season == null) eps = eps.filter(e => (e.season || 1) === ctx.season);
        const hit = eps.find(e => epNumber(e) === ctx.episode) || (eps.length === 1 && ctx.episode === 1 ? eps[0] : null);
        if (!hit) continue;
        return { ext: src.ext, data: hit.data, url: m.url };
      }
      if (!eps.length) continue;
      return { ext: src.ext, data: eps[0].data, url: m.url };
    } catch (e) { last = e; }
  }
  throw last || new Error(src.label + (ctx.tv ? ' does not have season ' + ctx.season + ', episode ' + ctx.episode + ' yet.' : ' could not open this title.'));
}
async function startPlayback(ctx, src) {
  const r = await resolveSource(ctx, src);
  ctx = Object.assign({}, ctx, { srcId: src.id });
  const tag = ctx.tv ? `S${ctx.season}·E${ctx.episode}` + (ctx.epTitle && !genericEp.test(ctx.epTitle) ? ' · ' + ctx.epTitle : '') : '';
  const full = ctx.title + (tag ? ' — ' + tag : '');
  if (r.embedUrl) { ctx = Object.assign({}, ctx, { embedUrl: r.embedUrl }); toast('Finding the stream on ' + src.label + '… this can take up to a minute'); }
  const pst = ctx.poster && ctx.poster.length < 3000 ? ctx.poster : '';
  SS.set('player', { ext: r.ext, data: r.data, url: r.url || '', title: full, poster: pst, back: ctx.back, idx: 0, episodes: null, seriesTitle: ctx.title, year: ctx.year || '', tctx: ctx });
  goto('#/player');
}
const TF = {
  /** Same episode on another server (used by the player and the embed page). */
  async switchServer(tc, id) {
    const src = (tc.srcs || []).find(s => s.id === id); if (!src) return;
    toast('Opening ' + src.label + '…');
    try { await startPlayback(tc, src); } catch (e) { toast(e.message, 'err'); }
  },
  async next(tc) {
    if (!tc.next) return;
    const src = (tc.srcs || []).find(s => s.id === tc.srcId) || (tc.srcs || [])[0]; if (!src) return;
    const n = tc.next;
    const ctx = Object.assign({}, tc, { season: n.season, episode: n.episode, epTitle: n.title || '', pkey: tc.key + '|S' + n.season + 'E' + n.episode, next: n.after || null });
    try { await startPlayback(ctx, src); } catch (e) { toast(e.message, 'err'); }
  }
};

// ---------------------------------------------------------------- the page
function pickMeta(list, title, year, tvHint) {
  const want = squash(title); if (!want) return null;
  const c = list.filter(x => squash(x.name) === want && (x.type === 'series' || !year || !x.year || Math.abs(x.year - year) <= 1));
  if (!c.length) return null;
  c.sort((a, b) => ((tvHint === null || (a.type === 'series') === tvHint) ? 0 : 1) - ((tvHint === null || (b.type === 'series') === tvHint) ? 0 : 1)
    || (year && a.year ? Math.abs(a.year - year) : 0) - (year && b.year ? Math.abs(b.year - year) : 0));
  return c[0];
}
function openTrailer(yt, title) {
  const root = document.getElementById('modal-root');
  const close = () => { box.remove(); document.removeEventListener('keydown', onKey); };
  const onKey = (e) => { if (e.key === 'Escape') close(); };
  const box = h('div', { class: 't-modal', onclick: (e) => { if (e.target === box) close(); } },
    h('div', { class: 't-mbox' }, h('button', { class: 't-mx', type: 'button', 'aria-label': 'Close', onclick: close }, '✕'),
      h('iframe', { src: 'https://www.youtube-nocookie.com/embed/' + encodeURIComponent(yt) + '?autoplay=1&rel=0', allow: 'autoplay; encrypted-media; picture-in-picture; fullscreen', allowfullscreen: 'true', title: 'Trailer: ' + title })));
  document.addEventListener('keydown', onKey); root.append(box);
}

pages.title = async function (p, token) {
  const gid = p.get('g'); const g = gid ? GROUPS[gid] : null;
  const T = {
    title: (p.get('q') || (g && g.title) || '').trim(), year: parseInt(p.get('year'), 10) || (g && g.year) || 0,
    tv: p.get('t') ? /^(tv|series)$/.test(p.get('t')) : (g ? g.kind === 'tv' : null), imdb: p.get('imdb') || '', tmdb: '', meta: null,
    poster: (g && g.poster) || '', bg: '', sources: [], searching: true, sel: '', userSel: false, eps: [], season: null, showAll: false,
    group: g, epRows: [], cast: [], info: null
  };
  if (!T.title && !T.imdb && !g) { setView(h('div', { class: 'empty' }, 'Nothing selected. ', h('a', { href: '#/home' }, 'Go home'))); return; }
  const live = () => token === renderToken;
  const myHash = location.hash;

  // ---- shell
  const heroBox = h('div'), srcBox = h('div', { class: 't-srcwrap' }), bodyBox = h('div');
  const wrap = h('div', { class: 't-page' }, h('div', { class: 't-bg' }), h('div', { class: 't-shade' }),
    h('div', { class: 't-in' }, h('div', { class: 't-top' }, h('button', { class: 't-back', type: 'button', onclick: backOrHome }, '‹ Back')), heroBox, srcBox, bodyBox));
  const bgEl = wrap.querySelector('.t-bg');
  setView(wrap);

  // ---- helpers bound to this page
  const hasSeasons = () => T.tv && T.eps.length > 0;
  const seasonList = () => [...new Set(T.eps.map(e => e.season))].sort((a, b) => (a === 0) - (b === 0) || a - b);
  const epsOf = (s) => T.eps.filter(e => e.season === s).sort((a, b) => a.episode - b.episode);
  const selSource = () => T.sources.find(s => s.id === T.sel) || null;
  const key = () => T.imdb || ('g:' + ((g && g.id) || Group.normalize(T.title)));
  function playOrder() { return T.eps.filter(e => e.season > 0).sort((a, b) => a.season - b.season || a.episode - b.episode); }
  function mkCtx(season, episode) {
    const order = playOrder(); const i = order.findIndex(e => e.season === season && e.episode === episode);
    const nx = i >= 0 && i + 1 < order.length ? order[i + 1] : null, nx2 = i >= 0 && i + 2 < order.length ? order[i + 2] : null;
    const ep = T.eps.find(e => e.season === season && e.episode === episode);
    const nxo = (e, after) => e ? { season: e.season, episode: e.episode, title: e.title, label: `S${e.season}·E${e.episode}` + (e.title ? ' · ' + e.title : ''), after } : null;
    return { key: key(), imdb: T.imdb, tmdb: T.tmdb, tv: !!T.tv, title: T.title, year: T.year || '', poster: T.poster, season: T.tv ? season : 0, episode: T.tv ? episode : 0,
      epTitle: ep ? ep.title : '', pkey: key() + '|' + (T.tv ? 'S' + season + 'E' + episode : 'movie'), back: myHash,
      next: T.tv ? nxo(nx, nxo(nx2, null)) : null, srcs: T.sources.map(lightSrc), srcId: T.sel };
  }
  async function play(season, episode) {
    const src = selSource();
    if (!src) { toast(T.searching ? 'Still looking for servers — one moment…' : 'No server has this title yet. Try again later or add more sources.', T.searching ? '' : 'err'); return; }
    const order = [src, ...T.sources.filter(s => s !== src)];
    // the chosen server first; if it cannot give a stream, the next servers are tried automatically (up to 3 more)
    let lastErr = null;
    for (let i = 0; i < Math.min(order.length, 4); i++) {
      const s = order[i];
      if (!live()) return;
      toast(i === 0 ? 'Opening ' + s.label + '…' : (lastErr ? lastErr.message.split('.')[0] + '. ' : '') + 'Trying ' + s.label + '…');
      try { await startPlayback(mkCtx(season, episode), s); return; }
      catch (e) { lastErr = e; }
    }
    toast((lastErr ? lastErr.message : 'No server could play this') + (order.length > 4 ? ' Pick another server from the list.' : ''), 'err');
  }

  // ---- hero
  let playBtn;
  function playTarget() {
    if (!T.tv) return { s: 0, e: 0, label: '▶ Play' };
    const rows = T.epRows.filter(r => r.el.isConnected);
    const part = rows.find(r => r.el.classList.contains('partial')), todo = rows.find(r => !r.el.classList.contains('done'));
    const r = part || todo || rows[0];
    const s = r ? r.ep.season : (T.season ?? 1), e = r ? r.ep.episode : 1;
    return { s, e, label: (part ? '▶ Resume ' : '▶ Play ') + (hasSeasons() ? `S${s}:E${e}` : '') };
  }
  // The stream is looked for while the viewer reads the page: when Play is pressed it is (nearly) there already.
  let warmed = '', warmTimer = 0;
  function prewarm() {
    if (!T.imdb || !live() || T.sources.some(s => s.kind === 'lib')) return;
    const t = playTarget();
    const d = [T.tv ? 'tv' : 'movie', T.imdb, T.tmdb || '', T.tv ? t.s : 1, T.tv ? t.e : 1].join('|');
    if (d === warmed) return;
    clearTimeout(warmTimer);
    warmTimer = setTimeout(() => { if (live() && warmed !== d) { warmed = d; bg('/api/embeds/prewarm', { data: d }); } }, 1500);
  }
  function paintPlay() { if (!playBtn) return; const t = playTarget(); playBtn.textContent = t.label.trim(); playBtn.dataset.s = t.s; playBtn.dataset.e = t.e; prewarm(); }
  async function paintHero() {
    const m = T.meta;
    const title = await englishText(T.title || '');
    if (!live()) return;
    const poster = h('div', { class: 'poster t-poster', style: 'background:' + colorFor(title) }, h('div', { class: 'ph', dir: 'auto' }, title));
    if (T.poster) { const img = h('img', { alt: '', referrerpolicy: 'no-referrer', src: T.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
    if (m && m.rating) poster.append(h('div', { class: 't-rate' }, '★ ' + m.rating));
    const bgUrl = T.bg || T.poster;
    if (bgUrl && bgUrl.length < 3000) bgEl.style.backgroundImage = 'url("' + bgUrl.replace(/["\\]/g, '') + '")';
    const badges = h('div', { class: 't-badges' },
      h('span', { class: 't-badge red' }, T.tv ? 'TV SERIES' : (T.tv === false ? 'MOVIE' : 'TITLE')),
      T.year ? h('span', { class: 't-badge' }, String(T.year)) : null,
      m && m.runtime ? h('span', { class: 't-badge' }, m.runtime.replace(/\s*min$/i, 'M').toUpperCase()) : null,
      m && m.status && T.tv ? h('span', { class: 't-badge' }, m.status) : null);
    const genres = h('div', { class: 't-genres' }, ((m && m.genres) || []).map(x => h('span', null, x)));
    imdbBox = h('div', { class: 't-imdbrow' });
    playBtn = h('button', { class: 'pill play', type: 'button', onclick: () => play(Number(playBtn.dataset.s), Number(playBtn.dataset.e)) }, '▶ Play');
    playBtn.dataset.s = T.tv ? 1 : 0; playBtn.dataset.e = T.tv ? 1 : 0;
    const wl = wlPill(catalogWL({ title: T.title, year: T.year, poster: T.poster && T.poster.length < 3000 ? T.poster : '', type: T.tv ? 'tv' : 'movie' }));
    const tr = m && m.trailers && m.trailers[0];
    heroBox.replaceChildren(h('div', { class: 't-hero' }, poster, h('div', { class: 't-info' }, badges,
      h('h1', { dir: 'auto' }, title), genres, imdbBox,
      h('div', { class: 'hbtns t-btns' }, playBtn, wl, tr ? h('button', { class: 'pill ghost', type: 'button', onclick: () => openTrailer(tr, title) }, '▶ Trailer') : null))));
    paintPlay(); paintImdb();
  }
  // ---- IMDb rating (yellow badge that opens the title on IMDb)
  let imdbBox = null;
  function paintImdb() {
    if (!imdbBox) return;
    const m = T.meta; const rating = (T.info && T.info.rating) || (m && m.rating) || '', votes = T.info && T.info.votes;
    if (!T.imdb) { imdbBox.replaceChildren(); return; }
    const fmt = (n) => n >= 1e6 ? (n / 1e6).toFixed(1).replace(/\.0$/, '') + 'M votes' : n >= 1e3 ? Math.round(n / 1e3) + 'K votes' : n + ' votes';
    imdbBox.replaceChildren(h('a', { class: 't-imdb' + (rating ? '' : ' none'), href: 'https://www.imdb.com/title/' + T.imdb + '/', target: '_blank', rel: 'noopener noreferrer', title: 'Open on IMDb' },
      h('span', { class: 't-imdb-logo' }, 'IMDb'),
      rating ? h('span', { class: 't-imdb-r' }, h('b', null, '\u2605 ' + rating), h('small', null, '/10' + (votes ? ' \u00b7 ' + fmt(votes) : ''))) : h('span', { class: 't-imdb-r' }, h('small', null, 'Not rated yet'))));
  }

  // ---- servers
  function paintSources() {
    if (!live()) return;
    const catRank = (s) => SRC_CATS.findIndex(c => c.id === srcCat(s));
    const list = [...T.sources].sort((a, b) => catRank(a) - catRank(b));
    const chip = (s) => h('button', { class: 't-src' + (s.id === T.sel ? ' on' : '') + (s.dead ? ' dim' : ''), type: 'button', title: s.hint || '', onclick: () => { T.sel = s.id; T.userSel = true; LS.set('srcpref', s.id); paintSources(); } },
      h('i', { class: 'dot k-' + s.kind }), h('b', null, s.label), h('small', null, '(' + s.sub + ')'));
    const sections = SRC_CATS.map(cat => ({ cat, items: list.filter(s => srcCat(s) === cat.id) })).filter(g => g.items.length)
      .map(g => h('div', { class: 't-srcgroup' },
        h('div', { class: 't-srccat' }, h('b', null, g.cat.label), h('small', null, g.cat.sub)),
        h('div', { class: 't-srcs' }, g.items.map(chip))));
    if (T.searching) sections.push(h('div', { class: 't-srcs' }, h('span', { class: 't-src busy' }, h('span', { class: 'spinner' }), 'Finding servers…')));
    if (!sections.length) sections.push(h('span', { class: 't-nosrc' }, 'No server has this title yet. Turn on more extensions, or add a source in Extensions.'));
    srcBox.replaceChildren(h('div', { class: 't-label' }, 'SERVER SOURCE:'), ...sections);
  }
  function addSource(s) {
    const have = T.sources.find(x => x.id === s.id);
    if (have) {   // same extension found again (e.g. more seasons): merge its entries
      if (s.members) { const seen = new Set((have.members || []).map(m => m.url)); have.members = (have.members || []).concat(s.members.filter(m => !seen.has(m.url))); }
      return;
    }
    T.sources.push(s);
    if (!T.userSel) { const pref = LS.get('srcpref', ''); const order = [...T.sources].sort((a, b) => ({ lib: -1, ext: 0, embed: 1, addon: 2 })[a.kind] - ({ lib: -1, ext: 0, embed: 1, addon: 2 })[b.kind]); T.sel = (T.sources.find(x => x.id === pref && !x.dead) || T.sources.find(x => x.kind === 'lib') || T.sources.find(x => x.id === 'embed:auto') || order.find(x => !x.dead) || order[0]).id; }
    paintSources();
  }

  // ---- cast: picture + name open the person's page (all their movies and shows)
  function castCards() {
    return T.cast.map(c => {
      const av = h('div', { class: 't-av', style: 'background:' + colorFor(c.name) }, initials(c.name));
      if (c.photo) { const im = new Image(); im.referrerPolicy = 'no-referrer'; im.onload = () => { av.style.backgroundImage = 'url("' + c.photo.replace(/["\\]/g, '') + '")'; av.textContent = ''; }; im.src = c.photo; }
      return h('a', { class: 't-cm', href: hashOf('person', { id: c.id || '', name: c.name }), title: 'All movies and shows with ' + c.name }, av, h('b', null, c.name), c.character ? h('small', null, c.character) : null);
    });
  }
  function paintCast() { const box = document.getElementById('t-cast-box'); if (box) box.replaceChildren(...castCards()); }
  async function loadCast() {
    if (!T.imdb) return;
    try {
      const r = await api('/api/cast?imdb=' + T.imdb);
      if (!live()) return;
      if (r.info) { T.info = r.info; if (r.info.cast && r.info.cast.length) T.cast = r.info.cast; paintImdb(); paintCast(); }
    } catch { }
    const miss = T.cast.filter(c => !c.id).map(c => c.name);   // names IMDb's cast list did not give an id for: look each one up
    if (miss.length) {
      try {
        const r = await api('/api/people?names=' + encodeURIComponent(miss.join('|')));
        if (!live()) return;
        for (const c of T.cast) { const x = r.people && r.people[c.name]; if (x && !c.id) { c.id = x.id || ''; if (x.photo) c.photo = x.photo; } }
        paintCast();
      } catch { }
    }
  }
  // ---- overview / cast / seasons / episodes
  function paintBody() {
    if (!live()) return;
    const m = T.meta; const out = [];
    const overview = (m && m.description) || (T.fallbackDesc || '');
    if (overview) out.push(h('section', { class: 't-sec' }, h('h2', null, 'Overview'), h('p', { class: 't-over', dir: 'auto' }, overview)));
    if (T.cast.length) out.push(h('section', { class: 't-sec' }, h('h2', null, 'Top Cast', h('span', { class: 't-count' }, 'tap a picture for their movies & shows')),
      h('div', { class: 't-cast', id: 't-cast-box' }, castCards())));
    if (hasSeasons()) {
      const seasons = seasonList();
      if (T.season == null || !seasons.includes(T.season)) T.season = SS.get('tsel:' + key(), null) ?? seasons.find(s => s > 0) ?? seasons[0];
      if (!seasons.includes(T.season)) T.season = seasons.find(s => s > 0) ?? seasons[0];
      // a season tile uses its own poster when that poster is unique to the season; otherwise the season's first episode still; the show poster last
      const seasonPoster = (n) => { const gm = g && (g.members || []).find(x => x.season === n && x.poster); const sm = T.sources.flatMap(s => s.members || []).find(x => x.season === n && x.poster); return (gm && gm.poster) || (sm && sm.poster) || ''; };
      const spAll = seasons.map(seasonPoster);
      const dupCount = new Map(); T.eps.forEach(e => { if (e.thumb) dupCount.set(e.thumb, (dupCount.get(e.thumb) || 0) + 1); });
      const cleanThumb = (u) => (u && (dupCount.get(u) || 0) < 2) ? u : '';   // one picture shared by several episodes is not shown
      const stillOf = (n) => { const ep = epsOf(n).find(e => cleanThumb(e.thumb)); return ep ? ep.thumb : ''; };
      // a show with several seasons never repeats its show poster across season tiles: such a tile shows a plain placeholder instead
      const memberPoster = (n) => { const sp = seasonPoster(n); if (sp && sp !== T.poster && spAll.filter(x => x === sp).length === 1) return sp; return stillOf(n) || (seasons.length === 1 ? T.poster : ''); };
      out.push(h('section', { class: 't-sec' }, h('h2', null, h('span', { class: 't-ico' }, '☰'), 'Seasons', h('span', { class: 't-count' }, seasons.length + (seasons.length === 1 ? ' Season' : ' Seasons'))),
        h('div', { class: 't-seasons' }, seasons.map(n => {
          const pu = memberPoster(n);
          const el = h('button', { class: 't-season' + (n === T.season ? ' on' : ''), type: 'button', onclick: () => { T.season = n; T.showAll = false; SS.set('tsel:' + key(), n); paintBody(); } },
            pu && pu.length < 3000 ? h('img', { alt: '', referrerpolicy: 'no-referrer', src: pu, onerror: (ev) => ev.target.remove() }) : null,
            n === T.season ? h('span', { class: 't-active' }, 'ACTIVE') : null,
            h('div', { class: 't-sl' }, h('b', null, n === 0 ? 'Specials' : 'Season ' + n), h('small', null, epsOf(n).length + ' eps')));
          return el;
        }))));
      const eps = epsOf(T.season); const shown = T.showAll ? eps : eps.slice(0, 48);
      T.epRows = [];
      const cards = shown.map(e => {
        const st = h('span', { class: 'epst' }), pl = h('span', { class: 't-epplay' }, '▶');
        const thumb = cleanThumb(e.thumb);
        const img = thumb ? h('img', { alt: '', loading: 'lazy', referrerpolicy: 'no-referrer', src: thumb, onerror: (ev) => ev.target.remove() }) : null;
        const el = h('button', { class: 't-ep', type: 'button', onclick: () => play(e.season, e.episode) },
          h('div', { class: 't-epimg', style: 'background:' + colorFor(T.title + e.episode) }, img, h('span', { class: 't-eptag' }, `S${e.season}:E${e.episode}`), pl),
          h('div', { class: 't-epbody' }, h('div', { class: 't-epmeta' }, h('span', null, 'EPISODE ' + e.episode), h('span', null, e.released ? fmtDate(e.released) : '')),
            h('div', { class: 't-eptitle', dir: 'auto' }, e.title || 'Episode ' + e.episode),
            e.overview ? h('p', { dir: 'auto' }, e.overview) : null, st));
        T.epRows.push({ el, ep: e, status: st, play: pl, imgBox: el.querySelector('.t-epimg') });
        return el;
      });
      out.push(h('section', { class: 't-sec' }, h('h2', null, h('span', { class: 't-ico' }, '▷'), 'Episodes'),
        h('div', { class: 't-eptabs' }, h('span', { class: 'chip on' }, (T.season === 0 ? 'Specials' : 'Season ' + T.season) + ' • ' + eps.length + ' Episodes')),
        h('div', { class: 't-eps' }, cards),
        eps.length > shown.length ? h('div', { class: 'row', style: 'justify-content:center;margin-top:16px' }, h('button', { onclick: () => { T.showAll = true; paintBody(); } }, 'Show all ' + eps.length + ' episodes')) : null));
    }
    bodyBox.replaceChildren(...out);
    
    if (hasSeasons()) decorate();
  }
  async function decorate() {
    const rows = T.epRows; if (!rows.length) return;
    const r = await bg('/api/progress/episodes', { items: rows.map(x => ({ ext: 'title', data: key() + '|S' + x.ep.season + 'E' + x.ep.episode })) });
    if (!r || !r.items || !live()) return;
    r.items.forEach((pr, i) => {
      const row = rows[i]; if (!row || !pr || !row.el.isConnected) return;
      const dur = pr.durationMs, pos = pr.positionMs, pct = pr.finished ? 100 : (dur > 0 ? Math.min(100, Math.round(pos * 100 / dur)) : 0);
      if (!pct) return;
      row.el.classList.add(pr.finished ? 'done' : 'partial');
      row.imgBox.append(h('span', { class: 'epbar' }, h('i', { style: 'width:' + pct + '%' })));
      row.status.textContent = pr.finished ? '✓ Watched' : fmtTime((dur - pos) / 1000) + ' left';
    });
    paintPlay();
  }

  // ---- 1) paint something at once
  paintHero(); paintSources(); paintBody();

  // ---- 2) who is this? (Cinemeta)
  try {
    if (!T.imdb) {
      const idm = SS.get('idm', {}); const ck = squash(T.title) + '|' + T.year + '|' + T.tv;
      if (idm[ck] !== undefined) { if (idm[ck]) T.imdb = idm[ck].imdb, T.tv = idm[ck].type === 'series'; }
      else if (T.title) {
        const r = await api('/api/meta/search?q=' + encodeURIComponent(cleanQ(T.title)));
        const hit = pickMeta(r.results || [], T.title, T.year, T.tv);
        idm[ck] = hit ? { imdb: hit.imdb, type: hit.type } : null; SS.set('idm', idm);
        if (hit) { T.imdb = hit.imdb; T.tv = hit.type === 'series'; }
      }
    }
    if (T.imdb) {
      const typ = T.tv === null ? 'movie' : (T.tv ? 'series' : 'movie');
      let r = null;
      try { r = await api('/api/meta?imdb=' + T.imdb + '&type=' + typ); } catch (e) { if (T.tv === null) r = await api('/api/meta?imdb=' + T.imdb + '&type=series'); else throw e; }
      T.meta = r.meta; T.tv = r.meta.type === 'series'; T.tmdb = r.meta.tmdb || ''; T.cast = (r.meta.cast || []).map(n => ({ name: n }));
      T.title = r.meta.name || T.title; T.year = r.meta.year || T.year; T.poster = r.meta.poster || T.poster; T.bg = r.meta.background || '';
      T.eps = (r.meta.videos || []).map(v => ({ season: v.season, episode: v.episode, title: v.title || '', overview: v.overview || '', thumb: v.thumb || '', released: v.released || '' }));
    }
  } catch (e) { /* no metadata: the sources still work */ }
  if (!live()) return;
  if (!T.title && g && g.members.length) {   // opened from a bare extension link: take the name from the extension
    try { const d = await loadDetails(g.members[0].ext, g.members[0].url); T.title = d.title || ''; T.year = T.year || d.year || 0; T.poster = T.poster || d.poster || ''; T.fallbackDesc = d.description || ''; if (T.tv === null) T.tv = (d.episodes || []).length > 1; } catch { }
    if (!live()) return;
  }
  if (T.tv === null) T.tv = false;
  await paintHero(); paintBody();
  loadCast();

  // ---- 3) servers: the extension the card came from first, then embeds + addons, then search every other extension
  const exts = await enabledExtensions().catch(() => []);
  const extName = new Map(exts.map(e => [e.internalName, e]));
  const addExtSource = (e, members) => addSource({ id: 'ext:' + e.internalName, kind: 'ext', cat: 'ext', ext: e.internalName, label: niceExt(e), sub: e.language === 'ar' ? 'Arabic' : 'Direct', members });
  if (g) {
    const by = new Map();
    for (const m of g.members) (by.get(m.ext) || by.set(m.ext, []).get(m.ext)).push({ url: m.url, season: m.season == null ? null : m.season, name: m.name, poster: m.poster || '' });
    for (const [x, ms] of by) { const e = extName.get(x); if (e) addExtSource(e, ms); }
  }
  if (T.imdb) {
    addSource({ id: 'embed:auto', kind: 'embed', cat: 'direct', label: 'Auto', sub: 'Fastest', hint: 'Asks the best servers at the same time and plays the first stream that works. Usually the quickest way to start.' });
    for (const em of EMBEDS) if (T[em.need]) addSource({ id: 'embed:' + em.id, kind: 'embed', cat: em.id === 'buzz' ? 'direct' : 'embed', label: em.name, sub: em.sub, hint: 'Finds the real stream and plays it in REFA3Y\u2019s own player, without ads.' });
    try {
      const ad = (await api('/api/addons')).addons.filter(a => a.enabled);
      for (const a of ad) addSource({ id: 'addon:' + a.id, kind: 'addon', cat: 'addon', addon: a.id, label: a.name.replace(/\s*Streams$/i, ''), sub: 'Stremio', hint: 'Stremio addon. Needs a debrid link to give playable streams.' });
    } catch { }
  }
  // your own files for this title (My Library) come first
  try {
    const L = await api('/api/library');
    const mine = (L.items || []).find(x => (T.imdb && x.imdb === T.imdb) || (!x.imdb && squash(x.title) === squash(T.title) && (x.type === 'series') === !!T.tv));
    if (mine) addSource({ id: 'lib', kind: 'lib', cat: 'lib', label: 'My Library', sub: 'Your files', hint: 'Your own file on the PC that runs REFA3Y.', files: mine.files.map(f => ({ id: f.id, season: f.season || 1, episode: f.episode || 0, size: f.size })) });
  } catch { }
  paintSources();
  // addons that cannot give a playable stream (torrent-only, no debrid) are greyed out instead of failing when clicked
  if (T.imdb) T.sources.filter(x => x.kind === 'addon').forEach(s => {
    bg('/api/links?ext=' + encodeURIComponent('stremio:' + s.addon) + '&data=' + encodeURIComponent((T.tv ? 'series|' + T.imdb + ':1:1' : 'movie|' + T.imdb)))
      .then((r) => { if (r && r.ok !== false && (r.links || []).length) return; if (!live()) return; s.dead = true; s.hint = 'No playable streams from this addon (torrent addons need a debrid link — see + Add Repo).'; if (T.sel === s.id && !T.userSel) { const alt = T.sources.find(x => !x.dead); if (alt) T.sel = alt.id; } paintSources(); });
  });
  const done = pool(exts, 3, async (e) => {
    const ms = await searchOneExt(e, T.title, T.year, T.tv);
    if (live() && ms.length) addExtSource(e, ms);
  }).then(() => { T.searching = false; paintSources(); });

  // ---- 4) extension-only shows (no metadata): build the episode list from the extensions
  if (T.tv && !T.eps.length) {
    await Promise.race([done, sleep(8000)]);
    if (!live()) return;
    const ms = T.sources.filter(s => s.kind === 'ext').flatMap(s => s.members.slice(0, 12).map(m => ({ s, m })));
    const seen = new Set(), eps = [];
    await pool(ms, 4, async ({ s, m }) => {
      const d = await loadDetails(s.ext, m.url);
      const list = await prepEpisodes(d.episodes || []);
      list.forEach((e, i) => {
        const season = m.season != null ? m.season : (e.season || 1), episode = epNumber(e) ?? i + 1, k = season + 'x' + episode;
        if (seen.has(k)) return; seen.add(k);
        eps.push({ season, episode, title: genericEp.test(e.name || '') ? '' : (e.name || ''), overview: '', thumb: e.poster || '', released: '' });
      });
      if (!T.fallbackDesc && d.description) T.fallbackDesc = d.description;
    });
    if (!live()) return;
    T.eps = eps; paintBody(); paintPlay();
  }
  await done;
  if (live() && !T.meta && !T.sources.length) paintBody();
};

// ---------------------------------------------------------------- embed page (full-screen iframe + server switcher)
pages.embed = function (_p, token) {
  const st = SS.get('embed', null);
  if (!st) { setView(h('div', { class: 'empty' }, 'Nothing is playing. ', h('a', { href: '#/home' }, 'Pick something from Home'))); return; }
  const tc = st.tctx || null;
  const goBack = () => { if (NAV > 0) history.back(); else location.hash = (tc && tc.back) || '#/home'; };
  const sel = tc && tc.srcs && tc.srcs.length > 1 ? h('select', { class: 't-sel', 'aria-label': 'Server', onchange: (e) => TF.switchServer(tc, e.target.value) },
    SRC_CATS.map(cat => { const items = tc.srcs.filter(s => srcCat(s) === cat.id); return items.length ? h('optgroup', { label: cat.label }, items.map(s => h('option', { value: s.id, selected: s.id === tc.srcId }, s.label + ' (' + s.sub + ')'))) : null; }).filter(Boolean)) : null;
  const frame = h('iframe', { class: 't-frame', src: st.url, allow: 'autoplay; fullscreen; encrypted-media; picture-in-picture', allowfullscreen: 'true', referrerpolicy: 'origin', title: st.title });
  setView(h('div', { class: 't-embed' },
    h('div', { class: 't-etop' }, h('button', { class: 't-back', type: 'button', onclick: goBack }, '‹ Back'), h('div', { class: 't-etitle', dir: 'auto' }, st.title), h('span', { class: 'grow' }), sel,
      tc && tc.next ? h('button', { class: 'pill light t-enext', type: 'button', onclick: () => TF.next(tc) }, 'Next ›') : null),
    frame,
    h('div', { class: 't-enote' }, 'REFA3Y could not pull a direct stream from this server, so its own web player is shown (it may show ads). Try another server for REFA3Y\u2019s player.')));
};

// ---------------------------------------------------------------- old entry points all lead here
pages.details = function (p) {
  const gid = p.get('g'), ext = p.get('ext'), url = p.get('url');
  let g = gid ? GROUPS[gid] : null;
  if (!g && ext && url) {
    g = { id: 'u' + (ext + url).replace(/\W/g, '').slice(-24), title: '', poster: '', label: '', year: null, kind: 'mv', seasons: [], members: [{ ext, url, name: '', season: null, poster: '' }] };
    GROUPS[g.id] = g; SS.set('groups', GROUPS);
  }
  if (!g) { setView(h('div', { class: 'empty' }, 'Nothing selected. ', h('a', { href: '#/home' }, 'Go home'))); return; }
  location.replace(hashOf('title', { g: g.id, q: g.title || '', year: g.year || '', t: g.kind === 'tv' ? 'tv' : 'movie' }));
};
pages.find = function (p) {
  const q = p.get('q') || '';
  if (!q) { location.replace('#/home'); return; }
  location.replace(hashOf('title', { q, year: p.get('year') || '', t: p.get('t') || 'movie' }));
};

// ---------------------------------------------------------------- "+ Add Repo": a CloudStream repository or a Stremio addon
function openAddSource(done) {
  const root = document.getElementById('modal-root');
  const input = h('input', { type: 'url', placeholder: 'https://…/plugins.json   or   https://…/manifest.json', 'aria-label': 'Repository or addon link' });
  const msg = h('div', { class: 'x-hint' });
  const close = () => { box.remove(); document.removeEventListener('keydown', onKey); };
  const onKey = (e) => { if (e.key === 'Escape') close(); };
  const add = h('button', { class: 'pill red', type: 'button', onclick: async () => {
    const url = input.value.trim(); if (!url) { msg.textContent = 'Paste a link first.'; msg.className = 'x-hint err'; return; }
    add.disabled = true; msg.className = 'x-hint'; msg.textContent = 'Checking the link…';
    try {
      const r = await post('/api/sources/add', { url });
      toast(r.kind === 'addon' ? 'Added Stremio addon “' + r.name + '”' : 'Added “' + r.name + '” — ' + r.count + ' extensions', 'ok');
      loadFooter(); close(); if (done) done();
    } catch (e) { msg.className = 'x-hint err'; msg.textContent = '✖ ' + e.message; add.disabled = false; }
  } }, 'Add');
  input.addEventListener('keydown', (e) => { if (e.key === 'Enter') add.click(); });
  const box = h('div', { class: 'x-modal', onclick: (e) => { if (e.target === box) close(); } },
    h('div', { class: 'x-box' }, h('h2', null, 'Add a repository'),
      h('div', { class: 'x-hint' }, 'Paste the link of a CloudStream repository (its ', h('code', null, 'plugins.json'), ' / ', h('code', null, 'repo.json'), ') or of a Stremio addon (its ', h('code', null, 'manifest.json'), ').'),
      input, msg, h('div', { class: 'row', style: 'justify-content:flex-end;margin-top:14px' }, h('button', { type: 'button', onclick: close }, 'Cancel'), add),
      h('div', { class: 'x-hint', style: 'margin-top:14px' }, 'Android plugins from a repository start switched off — turn on the ones you want in Extensions. Torrent addons (Torrentio, MediaFusion) only give playable streams when you configure them with a debrid service on their own web page and add that configured link here.')));
  document.addEventListener('keydown', onKey); root.append(box); setTimeout(() => input.focus(), 50);
}
function addonRow(a, refresh) {
  const sw = h('input', { type: 'checkbox', checked: a.enabled, 'aria-label': 'Enable ' + a.name });
  sw.addEventListener('change', async () => { try { await post('/api/addons/toggle', { id: a.id, enabled: sw.checked }); toast(sw.checked ? 'Addon enabled' : 'Addon disabled', 'ok'); } catch (e) { sw.checked = !sw.checked; toast(e.message, 'err'); } });
  const rm = h('button', { class: 'danger', onclick: async () => { if (!confirm('Remove "' + a.name + '"?')) return; try { await post('/api/addons/remove', { id: a.id }); toast('Removed', 'ok'); } catch (e) { toast(e.message, 'err'); } refresh(); } }, 'Remove');
  return h('div', { class: 'item' + (a.enabled ? '' : ' off') },
    h('div', { class: 'main' }, h('div', { class: 'name', dir: 'auto' }, a.name, h('span', { class: 'badge-s addon' }, 'STREMIO')),
      a.description ? h('div', { class: 'desc' }, a.description.length > 140 ? a.description.slice(0, 140) + '…' : a.description) : null, h('div', { class: 'url' }, a.url)),
    rm, h('label', { class: 'switch', title: 'Enable / disable' }, sw, h('i')));
}
