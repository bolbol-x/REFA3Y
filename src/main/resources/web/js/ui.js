/* REFA3Y UI layer: splash, hero carousel, scroll rows, watch later, Marvel/DC/Disney/Cartoon collections, browse pages.
   Loaded after app.js (shares its globals: h, api, bg, pages, GROUPS, ...). */

// ---------------------------------------------------------------- splash intro (once per browser session)
(function splash() {
  const el = document.getElementById('splash'); if (!el) return;
  let seen = false; try { seen = sessionStorage.getItem('splash') === '1'; sessionStorage.setItem('splash', '1'); } catch { }
  const reduced = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (seen || reduced) { el.remove(); return; }
  el.classList.add('go');
  const done = () => { el.classList.add('out'); el.style.pointerEvents = 'none'; setTimeout(() => el.remove(), 900); };
  const t = setTimeout(done, 3000);
  el.addEventListener('click', () => { clearTimeout(t); done(); });
})();

// ---------------------------------------------------------------- catalog (Marvel / DC / Disney / Cartoons)
const BRANDS = [
  { id: 'marvel', cls: 'bt-marvel', logo: 'MARVEL', sub: 'Movies & shows, by franchise' },
  { id: 'dc', cls: 'bt-dc', logo: 'DC', sub: 'Movies & shows, by franchise' },
  { id: 'disney', cls: 'bt-disney', logo: 'Disney', sub: 'Disney · Pixar · Star Wars' },
  { id: 'cartoon', cls: 'bt-cartoon', logo: 'CARTOONS', sub: 'Animation & classic shows' }
];
let CATALOG = null;
async function loadCatalog() {
  if (CATALOG) return CATALOG;
  try { const r = await fetch('data/catalog.json'); if (!r.ok) throw new Error('HTTP ' + r.status); CATALOG = await r.json(); }
  catch (e) { reportError('ui', 'Could not load the movie catalog (data/catalog.json): ' + e.message, {}, { quiet: true }); CATALOG = { collections: {} }; }
  return CATALOG;
}
const normT = (s) => String(s || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/&/g, ' and ')
  .replace(/[^a-z0-9\u0600-\u06ff]+/g, ' ').trim().replace(/^the /, '');
const findHash = (it) => it.imdb ? hashOf('title', { q: it.title, year: it.year || '', t: it.type || 'movie', imdb: it.imdb }) : hashOf('find', { q: it.title, year: it.year || '', t: it.type || 'movie' });

function brandTiles() {
  return h('div', { class: 'brands' }, BRANDS.map(b => h('a', { class: 'btile ' + b.cls, href: hashOf('collection', { c: b.id }), 'aria-label': b.logo },
    h('div', { class: 'bt' }, h('span', { class: 'bl' }, b.logo), h('small', null, b.sub)))));
}

function catalogCard(it) {
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(it.title) }, h('div', { class: 'ph' }, it.title));
  if (it.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: it.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  return h('a', { class: 'card', href: findHash(it) }, poster, wlButton(catalogWL(it)),
    h('div', { class: 't' }, it.title), h('div', { class: 's' }, it.year || ''));
}

// ---------------------------------------------------------------- scroll rows with ‹ › arrows
function scrollRow(title, cards, opts) {
  opts = opts || {};
  const row = h('div', { class: 'hrow' }, cards);
  const arrow = (side) => { const b = h('button', { class: 'rarrow ' + side, type: 'button', 'aria-label': side === 'l' ? 'Scroll left' : 'Scroll right' }); b.innerHTML = '<svg viewBox="0 0 24 24"><path d="M9 5l7 7-7 7"/></svg>'; return b; };
  const L = arrow('l'), R = arrow('r');
  const upd = () => { L.classList.toggle('off', row.scrollLeft < 6); R.classList.toggle('off', row.scrollLeft + row.clientWidth >= row.scrollWidth - 6); };
  row.addEventListener('scroll', upd, { passive: true });
  L.addEventListener('click', () => row.scrollBy({ left: -row.clientWidth * 0.85, behavior: 'smooth' }));
  R.addEventListener('click', () => row.scrollBy({ left: row.clientWidth * 0.85, behavior: 'smooth' }));
  setTimeout(upd, 80); setTimeout(upd, 600);
  return h('section', { class: 'provider', id: opts.id }, h('h2', { dir: 'auto' }, title, opts.sub ? h('span', { class: 'cnum' }, opts.sub) : null), h('div', { class: 'rowwrap' }, L, row, R));
}

// ---------------------------------------------------------------- watch later
const WL = new Map();   // key -> item
async function loadWL() {
  const r = await bg('/api/watchlater');
  if (r && r.items) { WL.clear(); r.items.forEach(i => WL.set(i.key, i)); syncWL(); }
  return r && r.items || [];
}
function syncWL() {
  document.querySelectorAll('[data-wl]').forEach(b => {
    const on = WL.has(b.dataset.wl);
    b.classList.toggle('on', on);
    if (b.classList.contains('wl')) { b.textContent = on ? '✓' : '+'; b.title = on ? 'Remove from Watch later' : 'Add to Watch later'; b.setAttribute('aria-label', b.title); }
    else b.textContent = on ? '✓ In watch later' : '+ Watch later';
  });
  const c = document.getElementById('wl-count'); if (c) { c.hidden = WL.size === 0; c.textContent = WL.size > 99 ? '99+' : String(WL.size); }
}
async function toggleWL(spec) {
  const had = WL.has(spec.key);
  if (had) WL.delete(spec.key); else WL.set(spec.key, Object.assign({ addedAt: Date.now() }, spec));
  syncWL();
  try {
    if (had) await post('/api/watchlater/remove', { key: spec.key });
    else await post('/api/watchlater/add', { key: spec.key, title: spec.title, poster: spec.poster || '', kind: spec.kind, payload: spec.payload });
    toast(had ? 'Removed from Watch later' : 'Added to Watch later', 'ok');
  } catch (e) {
    if (had) WL.set(spec.key, spec); else WL.delete(spec.key);
    syncWL(); toast('Could not update Watch later: ' + e.message, 'err');
  }
}
function wlButton(spec) {
  return h('button', { class: 'wl', type: 'button', 'data-wl': spec.key, onclick: (ev) => { ev.preventDefault(); ev.stopPropagation(); toggleWL(spec); } }, WL.has(spec.key) ? '✓' : '+');
}
function wlPill(spec) {
  const b = h('button', { class: 'pill light', type: 'button', 'data-wl': spec.key, onclick: (ev) => { ev.preventDefault(); ev.stopPropagation(); toggleWL(spec); } }, '+ Watch later');
  if (WL.has(spec.key)) { b.classList.add('on'); b.textContent = '✓ In watch later'; }
  return b;
}
function groupWL(g) {
  const src = GROUPS[g.id] || g;
  return { key: 'g:' + g.id, title: g.title, poster: g.poster && g.poster.length < 3000 ? g.poster : '', kind: 'group',
    payload: JSON.stringify({ id: src.id, title: src.title, poster: src.poster, label: src.label, year: src.year, kind: src.kind, seasons: src.seasons || [], members: src.members }) };
}
function catalogWL(it) {
  return { key: 'c:' + normT(it.title).replace(/ /g, '-').slice(0, 40) + ':' + (it.year || ''), title: it.title, poster: it.poster || '', kind: 'catalog',
    payload: JSON.stringify({ title: it.title, year: it.year, type: it.type || 'movie', imdb: it.imdb || '' }) };
}
function wlCardFor(it) {
  let p = null; try { p = JSON.parse(it.payload); } catch { }
  if (!p) return null;
  let href;
  if (it.kind === 'group') { if (!p.members || !p.members.length) return null; GROUPS[p.id] = p; SS.set('groups', GROUPS); href = hashOf('details', { g: p.id, ext: p.members[0].ext, url: p.members[0].url }); }
  else href = findHash(p);
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(it.title) }, h('div', { class: 'ph', dir: 'auto' }, it.title));
  if (it.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: it.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  const spec = { key: it.key, title: it.title, poster: it.poster, kind: it.kind, payload: it.payload };
  const btn = wlButton(spec);
  btn.addEventListener('click', () => setTimeout(() => { if (!WL.has(spec.key)) { card.remove(); if (!document.querySelector('#view .card')) pages.watchlater({ get: () => null }, renderToken); } }, 60));
  const card = h('a', { class: 'card', href }, poster, btn, h('div', { class: 't', dir: 'auto' }, it.title), h('div', { class: 's' }, p.year || ''));
  return card;
}
pages.watchlater = async function (_p, token) {
  setView(loading('Loading your list…'));
  const items = await loadWL();
  if (token !== renderToken) return;
  const cards = items.map(wlCardFor).filter(Boolean);
  setView(h('div', { class: 'pagehead' }, h('h1', null, 'Watch later'), h('span', { class: 'muted' }, cards.length ? cards.length + (cards.length === 1 ? ' title' : ' titles') : '')),
    cards.length ? h('div', { class: 'grid', style: 'margin-top:16px' }, cards)
      : h('div', { class: 'empty', style: 'margin-top:18px' }, h('h2', null, 'Your list is empty'), h('p', null, 'Tap the ', h('b', null, '+'), ' on any poster to save it here for later.')));
};

// ---------------------------------------------------------------- hero carousel
function buildHero(slides) {
  const el = h('div', { class: 'hero' });
  const dots = h('div', { class: 'hdots' });
  let cur = 0, elapsed = 0, hover = false, connected = false;
  const slideEls = slides.map((sl, i) => {
    const bg = h('div', { class: 'hbg' });
    if (sl.poster) bg.style.backgroundImage = 'url("' + String(sl.poster).replace(/"/g, '%22') + '")';
    const img = sl.poster ? h('img', { alt: '', referrerpolicy: 'no-referrer', src: sl.poster }) : null;
    if (img) img.addEventListener('error', () => img.remove());
    const desc = h('p', { class: 'hdesc', dir: 'auto' }, sl.desc || '');
    const body = h('div', { class: 'hbody' },
      h('h2', { class: 'htitle', dir: 'auto' }, sl.title),
      h('div', { class: 'hmeta' }, sl.meta || ''),
      desc,
      h('div', { class: 'hbtns' }, h('a', { class: 'pill play', href: sl.href }, '▶ Play'), wlPill(sl.wl)));
    const s = h('div', { class: 'hslide' + (i === 0 ? ' on' : ''), 'aria-hidden': i === 0 ? 'false' : 'true' }, bg, h('div', { class: 'hshade' }), img ? h('div', { class: 'hposter' }, img) : null, body);
    sl._desc = desc;
    return s;
  });
  async function fillDesc(i) {
    const sl = slides[i]; if (!sl || sl._loaded || !sl.describe) return; sl._loaded = true;
    try { const d = await sl.describe(); if (d) sl._desc.textContent = String(d).replace(/\s+/g, ' ').slice(0, 260); } catch { /* optional */ }
  }
  function show(i) {
    cur = (i + slides.length) % slides.length; elapsed = 0;
    slideEls.forEach((s, k) => { s.classList.toggle('on', k === cur); s.setAttribute('aria-hidden', k === cur ? 'false' : 'true'); });
    [...dots.children].forEach((d, k) => { d.classList.toggle('on', false); d.classList.toggle('seen', k < cur); void d.offsetWidth; d.classList.toggle('on', k === cur); });
    fillDesc(cur);
  }
  slides.forEach((sl, i) => dots.append(h('button', { type: 'button', 'aria-label': 'Show ' + sl.title, onclick: () => show(i) }, h('i'))));
  el.append(...slideEls, dots);
  el.addEventListener('mouseenter', () => { hover = true; }); el.addEventListener('mouseleave', () => { hover = false; });
  const timer = setInterval(() => {
    if (el.isConnected) connected = true; else if (connected) { clearInterval(timer); return; }
    if (!connected || hover || document.hidden || slides.length < 2) return;
    elapsed += 250; if (elapsed >= 9000) show(cur + 1);
  }, 250);
  show(0);
  return el;
}
function heroFromGroups(groups) {
  return buildHero(groups.map(g => {
    const m0 = g.members[0];
    return { title: g.title, poster: g.poster, meta: [g.year, g.seasons && g.seasons.length > 1 ? g.seasons.length + ' seasons' : ''].filter(Boolean).join(' · '),
      href: hashOf('details', { g: g.id, ext: m0.ext, url: m0.url }), wl: groupWL(g),
      describe: async () => { const d = await loadDetails(m0.ext, m0.url); return englishText(d.description || ''); } };
  }));
}
function catalogHero() {
  const box = h('div', null, h('div', { class: 'hero' }, loading('Loading…')));
  loadCatalog().then(cat => {
    const all = [];
    for (const c of Object.values(cat.collections)) for (const f of c.franchises) for (const it of f.items) if (it.poster && it.type === 'movie' && it.year >= 2005) all.push(it);
    if (!all.length) { box.replaceChildren(); return; }
    for (let i = all.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [all[i], all[j]] = [all[j], all[i]]; }
    box.replaceChildren(buildHero(all.slice(0, 6).map(it => ({ title: it.title, poster: it.poster, meta: it.year, desc: it.about, href: findHash(it), wl: catalogWL(it) }))));
  });
  return box;
}

// ---------------------------------------------------------------- sorting (search + browse)
const SORTS = [['best', 'Best match'], ['az', 'A–Z'], ['new', 'Newest']];
const getSort = () => { const m = LS.get('sort', 'best'); return SORTS.some(x => x[0] === m) ? m : 'best'; };
function sortBar(mode, onPick) {
  return h('div', { class: 'sortbar' }, h('span', { class: 'lbl' }, 'Sort by'),
    SORTS.map(([id, label]) => h('button', { class: 'chip' + (id === mode ? ' on' : ''), type: 'button', onclick: () => onPick(id) }, label)));
}
function relevance(g, q) {
  const t = normT(g.title), n = normT(q);
  if (!n) return 9;
  if (t === n) return 0;
  if (t.startsWith(n + ' ')) return 1;
  if ((' ' + t + ' ').includes(' ' + n + ' ')) return 2;
  if (t.includes(n)) return 3;
  const toks = n.split(' ').filter(Boolean), hit = toks.filter(x => t.includes(x)).length;
  return hit === toks.length ? 4 : hit ? 5 : 6;
}
function sortGroups(groups, mode, q) {
  const list = groups.map((g, i) => ({ g, i }));
  if (mode === 'az') list.sort((a, b) => a.g.title.localeCompare(b.g.title, 'en', { sensitivity: 'base', numeric: true }) || a.i - b.i);
  else if (mode === 'new') list.sort((a, b) => (b.g.year || 0) - (a.g.year || 0) || a.i - b.i);
  else if (q) list.sort((a, b) => relevance(a.g, q) - relevance(b.g, q) || ((b.g.pop || 0) - (a.g.pop || 0)) || (b.g.members.length - a.g.members.length) || a.i - b.i);
  return list.map(x => x.g);
}

// ---------------------------------------------------------------- Movies / TV Shows pages
pages.browse = async function (p, token) {
  const type = p.get('type') === 'tv' ? 'tv' : 'movies';
  const label = type === 'tv' ? 'TV Shows' : 'Movies';
  const holder = h('div', null, loading('Loading ' + label.toLowerCase() + '…'));
  setView(h('div', { class: 'pagehead' }, h('h1', null, label)), holder);
  let data;
  try { data = await api('/api/home?filter=' + type + (pages.browse.force ? '&refresh=1' : '')); }
  catch (e) { if (token !== renderToken) return; holder.replaceChildren(h('div', { class: 'empty err' }, e.message)); return; }
  pages.browse.force = false;
  if (token !== renderToken) return;
  const entries = [];
  for (const pr of data.providers.filter(x => !x.error)) {
    const secs = (pr.sections && pr.sections.length) ? pr.sections : ((pr.items && pr.items.length) ? [{ items: pr.items }] : []);
    secs.forEach(sec => (sec.items || []).forEach((it, i) => entries.push({ item: it, ext: pr.internalName, rank: i })));
  }
  let groups = Group.groupItems(entries);
  groups = groups.filter(g => type === 'tv' ? g.kind === 'tv' : g.kind !== 'tv');
  rememberGroups(groups);
  if (!groups.length) { holder.replaceChildren(data.providers.length ? h('div', { class: 'empty' }, h('h2', null, 'Nothing here yet'), h('p', null, 'Your sources did not return any ' + label.toLowerCase() + '. Try Search.')) : emptyNoExtensions()); return; }
  const bar = h('div'), grid = h('div');
  const draw = () => { const m = getSort(); bar.replaceChildren(sortBar(m, (x) => { LS.set('sort', x); draw(); })); grid.replaceChildren(h('div', { class: 'grid' }, sortGroups(groups, m, '').map(groupCard))); };
  draw();
  holder.replaceChildren(bar, grid, h('div', { class: 'row', style: 'margin-top:18px' }, h('button', { onclick: () => { pages.browse.force = true; route(); } }, '↻ Refresh')));
};

// ---------------------------------------------------------------- collections
pages.collections = async function (_p, token) {
  const cat = await loadCatalog();
  if (token !== renderToken) return;
  setView(h('div', { class: 'pagehead' }, h('h1', null, 'Collections')),
    h('p', { class: 'muted' }, 'Pick a universe. Every movie and TV show is listed by franchise.'),
    h('div', { class: 'brands', style: 'margin-top:18px' }, BRANDS.map(b => {
      const c = cat.collections[b.id]; const n = c ? c.franchises.reduce((a, f) => a + f.items.length, 0) : 0;
      return h('a', { class: 'btile big ' + b.cls, href: hashOf('collection', { c: b.id }), style: 'aspect-ratio:16/9' },
        h('div', { class: 'bt' }, h('span', { class: 'bl' }, b.logo), h('small', null, n ? n + ' titles' : b.sub)));
    })));
};
pages.collection = async function (p, token) {
  const id = p.get('c') || 'marvel';
  const b = BRANDS.find(x => x.id === id) || BRANDS[0];
  setView(loading('Loading…'));
  const cat = await loadCatalog();
  if (token !== renderToken) return;
  const c = cat.collections[b.id];
  if (!c) { setView(h('div', { class: 'empty' }, h('h2', null, 'This collection is not available'), h('p', null, 'The catalog file is missing. Rebuild the app or run tools/build_catalog.py.'))); return; }
  const total = c.franchises.reduce((a, f) => a + f.items.length, 0);
  const posters = [];
  c.franchises.forEach(f => f.items.forEach(it => { if (it.poster) posters.push(it.poster); }));
  const pick = []; for (let i = 0; i < 9 && posters.length; i++) pick.push(posters.splice(Math.floor(Math.random() * posters.length), 1)[0]);
  const chero = h('div', { class: 'chero ' + b.cls },
    h('div', { class: 'collage' }, pick.map(u => { const i = h('i'); i.style.backgroundImage = 'url("' + u + '")'; return i; })),
    h('h1', null, c.name), h('p', null, total + ' titles · ' + c.franchises.length + ' franchises · ' + (c.tagline || '')));
  const rows = c.franchises.map((f, i) => scrollRow(f.name, f.items.map(catalogCard), { id: 'fr' + i, sub: f.items.length + (f.items.length === 1 ? ' title' : ' titles') }));
  const jump = h('div', { class: 'jump' }, c.franchises.map((f, i) => h('button', { class: 'chip', type: 'button', onclick: () => { const t = document.getElementById('fr' + i); if (t) t.scrollIntoView({ behavior: 'smooth', block: 'start' }); } }, f.name)));
  setView(chero,
    h('div', { class: 'hint' }, 'Tap a title to find it on your sources. Titles are shown even if none of your extensions has them yet.'),
    jump, ...rows);
};

// ---------------------------------------------------------------- catalog title -> best match on the user's sources
function bestMatch(groups, title, year, type) {
  const want = normT(title); let best = null, bestScore = 99;
  for (const g of groups) {
    const t = normT(g.title); if (!t) continue;
    const yOk = type === 'tv' || !year || !g.year || Math.abs(g.year - year) <= 1;
    if (!yOk) continue;                                   // same title but a different year = a different film
    let sc = 99;
    if (t === want) sc = g.year || type === 'tv' ? 0 : 1;
    else if (g.year && year && (t.startsWith(want + ' ') || want.startsWith(t + ' ')) && Math.abs(t.length - want.length) <= 6) sc = 2;
    if (sc < bestScore || (sc === bestScore && best && g.members.length > best.members.length)) { best = g; bestScore = sc; }
  }
  return bestScore < 99 ? best : null;
}
pages.find = async function (p, token) {
  const q = p.get('q') || '', year = parseInt(p.get('year'), 10) || 0, type = p.get('t') || 'movie';
  if (!q) { location.replace('#/home'); return; }
  setView(h('div', { class: 'loading' }, h('span', { class: 'spinner' }), h('div', { style: 'margin-top:12px;font-size:1.1rem' }, 'Finding “' + q + '” on your sources…')));
  const clean = (s) => s.replace(/[:!*?"“”]/g, ' ').replace(/\s+/g, ' ').trim();
  const queries = [clean(q)]; const base = clean(q.split(/[:–—]/)[0]); if (base && base !== queries[0] && base.length > 3) queries.push(base);
  let all = [], failed = 0;
  for (const qq of queries) {
    let data;
    try { data = await api('/api/search?q=' + encodeURIComponent(qq) + '&filter=all'); } catch (e) { failed++; continue; }
    if (token !== renderToken) return;
    const entries = [];
    for (const g of data.providers.filter(x => !x.error)) (g.items || []).forEach((it, i) => entries.push({ item: it, ext: g.internalName, rank: i }));
    const groups = Group.groupItems(entries);
    rememberGroups(groups);
    all = all.concat(groups.filter(g => !all.some(x => x.id === g.id)));
    const hit = bestMatch(groups, q, year, type);
    if (hit) { const m0 = hit.members[0]; location.replace(hashOf('details', { g: hit.id, ext: m0.ext, url: m0.url })); return; }
  }
  if (token !== renderToken) return;
  setView(h('div', { class: 'pagehead' }, h('h1', null, q)),
    h('div', { class: 'empty', style: 'margin-top:16px' }, h('h2', null, failed === queries.length ? 'Could not search right now' : 'Not found on your sources'),
      h('p', null, failed === queries.length ? 'None of your extensions answered. Check Extensions or try again.' : 'None of your enabled extensions has this title (yet). Turn on more extensions in Extensions, or try the closest results below.'),
      h('div', { class: 'row', style: 'justify-content:center;margin-top:10px' }, h('button', { class: 'primary', onclick: () => { location.hash = hashOf('search', { q }); } }, 'Search for “' + q + '”'), h('button', { onclick: () => history.back() }, '← Back'))),
    all.length ? [h('h2', { style: 'margin-top:22px' }, 'Closest results'), h('div', { class: 'grid' }, sortGroups(all, 'best', q).slice(0, 18).map(groupCard))] : null);
};

// ---------------------------------------------------------------- surprise me
pages.surprise = async function () {
  const mine = Object.values(GROUPS).filter(g => g && g.members && g.members.length);
  const cat = await loadCatalog();
  const pool = []; for (const c of Object.values(cat.collections)) for (const f of c.franchises) for (const it of f.items) pool.push(it);
  if (mine.length && (!pool.length || Math.random() < 0.5)) { const g = mine[Math.floor(Math.random() * mine.length)]; location.replace(hashOf('details', { g: g.id, ext: g.members[0].ext, url: g.members[0].url })); return; }
  if (pool.length) { location.replace(findHash(pool[Math.floor(Math.random() * pool.length)])); return; }
  location.replace('#/home');
};

// ---------------------------------------------------------------- start-up
loadWL();
