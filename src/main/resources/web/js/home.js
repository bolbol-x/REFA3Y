/* REFA3Y home, organised like a streaming app: Home · Movies · TV Shows · Anime.
   Home / Movies / TV come from Cinemeta (clean English lists), Anime from AniList. Loaded after watched.js (shares app.js / ui.js globals). */
'use strict';

const THIS_YEAR = new Date().getFullYear();
const HOME_TABS = [['home', 'Home', '#/home'], ['movies', 'Movies', '#/browse?type=movies'], ['tv', 'TV Shows', '#/browse?type=tv'],
  ['anime', 'Anime', '#/anime']];
function homeTabs(active) {
  return h('div', { class: 'htabs', role: 'tablist', 'aria-label': 'Sections' },
    HOME_TABS.map(([id, label, href]) => h('a', { class: 'htab' + (id === active ? ' on' : ''), href, role: 'tab', 'aria-selected': id === active ? 'true' : 'false' }, label)));
}
const typeOf = (t) => (t === 'movie' ? 'movie' : 'tv');

/** A poster card for something known by IMDb id (or just a title). */
function mCard(it) {
  const title = it.name || it.title || '';
  const type = typeOf(it.type);
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(title) }, h('div', { class: 'ph', dir: 'auto' }, title));
  if (it.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: it.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  if (it.rating) poster.append(h('span', { class: 'rb' }, '★ ' + it.rating));
  const params = { q: title, year: it.year || '', t: type }; if (it.imdb) params.imdb = it.imdb;
  const href = hashOf('title', params);
  const sub = [it.year || '', it.released ? fmtRel(it.released) : ''].filter(Boolean).join(' · ');
  return h('a', { class: 'card', href }, poster,
    wlButton(catalogWL({ title, year: it.year, poster: it.poster && it.poster.length < 600 ? it.poster : '', type, imdb: it.imdb || '' })),
    h('div', { class: 't', dir: 'auto' }, title), sub ? h('div', { class: 's' }, sub) : null);
}
function fmtRel(s) { const d = new Date(s); return isNaN(d) ? '' : d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' }); }

function rowMore(title, cards, href, more) {
  const sec = scrollRow(title, cards);
  if (href) sec.querySelector('h2').append(h('a', { class: 'seeall', href }, more || 'See all ›'));
  return sec;
}
const slotLoading = (label) => h('div', { class: 'slot-loading' }, h('span', { class: 'spinner' }), ' ' + label);

/** Fill a placeholder with a row when its data arrives (and remove it when there is nothing). */
function fillRow(slot, token, load, make) {
  Promise.resolve().then(load).then(r => {
    if (token !== renderToken) return;
    const el = make(r); if (el) slot.replaceChildren(el); else slot.remove();
  }).catch(() => { if (token === renderToken) slot.remove(); });
}

const heroFromRecent = (items) => buildHero(items.slice(0, 6).map(it => ({
  title: it.name, poster: it.imdb ? 'https://images.metahub.space/poster/large/' + it.imdb + '/img' : it.poster,
  meta: [it.year, it.rating ? '★ ' + it.rating : '', 'New'].filter(Boolean).join(' · '), desc: it.description || '',
  href: hashOf('title', { q: it.name, year: it.year || '', t: typeOf(it.type), imdb: it.imdb }), wl: catalogWL({ title: it.name, year: it.year, poster: it.poster || '', type: typeOf(it.type), imdb: it.imdb })
})));

// ---------------------------------------------------------------- Home
pages.home = async function (_p, token) {
  const s = STATUS || await loadStatus();
  const banner = s ? h('div', { class: 'banner', style: 'margin-top:18px' }, '📱 Open on other devices: ', h('code', null, s.lanUrl),
    s.hostUrl ? ['or ', h('code', null, s.hostUrl)] : null, h('a', { href: '#/settings', class: 'small' }, 'Not working?')) : null;
  const heroBox = h('div', null, h('div', { class: 'hero' }, loading('Loading…')));
  const cwBox = h('div');
  const spec = [
    { title: 'Recently added · ' + THIS_YEAR + ' movies', load: () => api('/api/recent?type=movie&year=' + THIS_YEAR + '&limit=40'), href: hashOf('recent', { type: 'movie', year: THIS_YEAR }),
      make: (r) => r.items.length ? rowMore('Recently added · ' + THIS_YEAR + ' movies', r.items.map(mCard), hashOf('recent', { type: 'movie', year: THIS_YEAR }), 'See all ' + r.total + ' ›') : null, hero: true },
    { title: 'New TV shows · ' + THIS_YEAR, load: () => api('/api/recent?type=tv&year=' + THIS_YEAR + '&limit=40'),
      make: (r) => r.items.length ? rowMore('New TV shows · ' + THIS_YEAR, r.items.map(mCard), hashOf('recent', { type: 'tv', year: THIS_YEAR }), 'See all ' + r.total + ' ›') : null },
    { title: 'Popular movies', load: () => api('/api/catalog?type=movie'), make: (r) => r.items.length ? rowMore('Popular movies', r.items.slice(0, 40).map(mCard), hashOf('browse', { type: 'movies' }), 'More ›') : null },
    { title: 'Popular TV shows', load: () => api('/api/catalog?type=tv'), make: (r) => r.items.length ? rowMore('Popular TV shows', r.items.slice(0, 40).map(mCard), hashOf('browse', { type: 'tv' }), 'More ›') : null },
    { title: 'Trending anime', load: () => api('/api/anime?list=trending'), make: (r) => r.items.length ? rowMore('Trending anime', r.items.slice(0, 30).map(mCard), '#/anime', 'More anime ›') : null },
    { title: 'Top rated movies', load: () => api('/api/catalog?type=movie&kind=imdbRating'), make: (r) => r.items.length ? rowMore('Top rated movies', r.items.slice(0, 40).map(mCard)) : null }
  ];
  const slots = spec.map(sp => h('div', { class: 'slot' }, slotLoading(sp.title)));
  setView(heroBox, homeTabs('home'), cwBox, brandTiles(), ...slots, banner);
  loadContinue(cwBox);
  spec.forEach((sp, i) => {
    fillRow(slots[i], token, sp.load, (r) => {
      if (sp.hero) {
        const pool = r.items.filter(x => x.imdb && x.poster).sort((a, b) => (parseFloat(b.rating) || 0) - (parseFloat(a.rating) || 0));
        const pick = pool.length >= 3 ? pool : r.items;
        if (pick.length >= 2) heroBox.replaceChildren(heroFromRecent(pick)); else heroBox.replaceChildren(catalogHero());
      }
      return sp.make(r);
    });
  });
  setTimeout(() => { if (token === renderToken && heroBox.querySelector('.loading')) heroBox.replaceChildren(catalogHero()); }, 12000);
};

// ---------------------------------------------------------------- Movies / TV Shows
const GENRES_MOVIE = ['Action', 'Comedy', 'Sci-Fi', 'Horror', 'Animation', 'Thriller', 'Romance', 'Crime', 'Adventure', 'Fantasy', 'Documentary'];
const GENRES_TV = ['Drama', 'Comedy', 'Crime', 'Sci-Fi', 'Animation', 'Reality-TV', 'Documentary', 'Mystery', 'Action', 'Fantasy'];
pages.browse = async function (p, token) {
  const tv = p.get('type') === 'tv';
  const kind = tv ? 'tv' : 'movie', label = tv ? 'TV Shows' : 'Movies';
  const lists = [
    { t: 'Recently added · ' + THIS_YEAR, load: () => api('/api/recent?type=' + kind + '&year=' + THIS_YEAR + '&limit=40'), more: hashOf('recent', { type: kind, year: THIS_YEAR }) },
    { t: 'Popular', load: () => api('/api/catalog?type=' + kind) },
    { t: 'Top rated', load: () => api('/api/catalog?type=' + kind + '&kind=imdbRating') }
  ].concat((tv ? GENRES_TV : GENRES_MOVIE).map(g => ({ t: g.replace('-', ' '), load: () => api('/api/catalog?type=' + kind + '&genre=' + encodeURIComponent(g)) })));
  const slots = lists.map(l => h('div', { class: 'slot' }, slotLoading(l.t)));
  setView(h('div', { class: 'pagehead' }, h('h1', null, label)), homeTabs(tv ? 'tv' : 'movies'), ...slots);
  // a few at a time, so the first rows appear at once
  let next = 0;
  const worker = async () => {
    while (next < lists.length && token === renderToken) {
      const i = next++, l = lists[i];
      try {
        const r = await l.load(); if (token !== renderToken) return;
        const items = (r.items || []).slice(0, 40);
        if (items.length) slots[i].replaceChildren(rowMore(l.t, items.map(mCard), l.more, r.total ? 'See all ' + r.total + ' ›' : null)); else slots[i].remove();
      } catch { slots[i].remove(); }
    }
  };
  await Promise.all([worker(), worker(), worker()]);
};

// ---------------------------------------------------------------- Recently added: everything of a year, newest first
pages.recent = async function (p, token) {
  const type = p.get('type') === 'tv' ? 'tv' : 'movie', year = parseInt(p.get('year'), 10) || THIS_YEAR;
  const grid = h('div', { class: 'grid' }), more = h('div', { class: 'row', style: 'justify-content:center;margin:18px 0' });
  const mk = (t, y) => h('a', { class: 'chip' + (t === type && y === year ? ' on' : ''), href: hashOf('recent', { type: t, year: y }) }, (t === 'movie' ? 'Movies ' : 'TV ') + y);
  const years = [THIS_YEAR, THIS_YEAR - 1, THIS_YEAR - 2];
  const head = h('div', { class: 'pagehead' }, h('h1', null, 'Recently added'), h('span', { class: 'muted', id: 'rc-count' }, ''));
  setView(head, homeTabs('home'), h('div', { class: 'chips' }, ['movie', 'tv'].flatMap(t => years.map(y => mk(t, y)))), grid, more, loading('Loading…'));
  let skip = 0, total = 0;
  async function load() {
    const r = await api('/api/recent?type=' + type + '&year=' + year + '&skip=' + skip + '&limit=60');
    if (token !== renderToken) return;
    total = r.total; skip += r.items.length;
    grid.append(...r.items.map(mCard));
    const cnt = document.getElementById('rc-count'); if (cnt) cnt.textContent = total + (type === 'movie' ? ' movies' : ' shows') + ' released in ' + year;
    document.querySelectorAll('#view > .loading').forEach(e => e.remove());
    if (!total) grid.replaceWith(h('div', { class: 'empty' }, h('h2', null, 'Nothing yet'), h('p', null, 'No ' + (type === 'movie' ? 'movies' : 'shows') + ' found for ' + year + '.')));
    more.replaceChildren(skip < total ? h('button', { class: 'primary', onclick: async (e) => { e.currentTarget.disabled = true; try { await load(); } catch (x) { toast(x.message, 'err'); } } }, 'Show more (' + (total - skip) + ' left)') : '');
  }
  try { await load(); } catch (e) { document.querySelectorAll('#view > .loading').forEach(x => x.remove()); grid.replaceWith(h('div', { class: 'empty err' }, e.message)); }
};

// ---------------------------------------------------------------- Anime (AniList)
pages.anime = async function (_p, token) {
  const names = { trending: 'Trending now', airing: 'Airing this season', popular: 'All-time popular', top: 'Top rated', movies: 'Anime movies', new: 'New this year' };
  const ids = Object.keys(names);
  const slots = ids.map(id => h('div', { class: 'slot' }, slotLoading(names[id])));
  setView(h('div', { class: 'pagehead' }, h('h1', null, 'Anime')), homeTabs('anime'), ...slots,
    h('p', { class: 'muted small', style: 'margin-top:14px' }, 'Lists from AniList. Opening a title searches all your sources for episodes.'));
  ids.forEach((id, i) => fillRow(slots[i], token, () => api('/api/anime?list=' + id), (r) => r.items.length ? scrollRow(names[id], r.items.map(mCard)) : null));
};

