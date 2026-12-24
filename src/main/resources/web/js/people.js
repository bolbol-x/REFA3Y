/* A person's page: photo, short biography and every movie and TV show they appear in (click a cast picture on a title page). */
pages.person = async function (p, token) {
  const id = p.get('id') || '', name = p.get('name') || '';
  if (!id && !name) { location.replace('#/home'); return; }
  setView(h('div', { class: 'loading' }, h('span', { class: 'spinner' }), h('div', { style: 'margin-top:12px;font-size:1.1rem' }, 'Loading ' + (name || 'this person') + '…')));
  let per;
  try { per = (await api('/api/person?' + new URLSearchParams({ id, name }).toString())).person; }
  catch (e) { if (token !== renderToken) return; setView(h('div', { class: 'empty' }, h('h2', null, 'Could not load this person'), h('p', { class: 'err' }, e.message), h('button', { onclick: () => backOrHome() }, '‹ Back'))); return; }
  if (token !== renderToken) return;

  const card = (t) => {
    const poster = h('div', { class: 'poster', style: 'background:' + colorFor(t.name) }, h('div', { class: 'ph', dir: 'auto' }, t.name));
    if (t.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: t.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
    if (t.rating) poster.append(h('div', { class: 't-rate sm' }, '\u2605 ' + t.rating));
    const tv = t.type === 'series';
    return h('a', { class: 'card', href: hashOf('title', { q: t.name, year: t.year || '', t: tv ? 'tv' : 'movie', imdb: t.imdb }) }, poster,
      h('div', { class: 't', dir: 'auto' }, t.name), h('div', { class: 's' }, (t.year || '') + (tv ? ' \u00b7 TV' : '')));
  };
  const section = (title, list, idv) => list.length ? h('section', { class: 't-sec', id: idv },
    h('h2', null, title, h('span', { class: 't-count' }, list.length + (list.length === 1 ? ' title' : ' titles'))),
    h('div', { class: 'grid' }, list.map(card))) : null;

  const av = h('div', { class: 'pp-photo', style: 'background:' + colorFor(per.name) }, initials(per.name));
  if (per.photo) { const im = new Image(); im.referrerPolicy = 'no-referrer'; im.onload = () => { av.style.backgroundImage = 'url("' + per.photo.replace(/["\\]/g, '') + '")'; av.textContent = ''; }; im.src = per.photo; }
  let bio = null;
  if (per.bio) {
    const short = per.bio.length > 360 ? per.bio.slice(0, 360).replace(/\s+\S*$/, '') + '…' : per.bio;
    const txt = h('p', { class: 'pp-bio', dir: 'auto' }, short);
    bio = h('div', null, txt, per.bio.length > 360 ? h('button', { class: 'pp-more', type: 'button', onclick: (e) => { const open = e.target.dataset.o === '1'; e.target.dataset.o = open ? '0' : '1'; txt.textContent = open ? short : per.bio; e.target.textContent = open ? 'Read more' : 'Show less'; } }, 'Read more') : null);
  }
  const movies = per.movies || [], shows = per.shows || [];
  const jump = (idv) => () => { const t = document.getElementById(idv); if (t) t.scrollIntoView({ behavior: 'smooth', block: 'start' }); };
  const empty = !movies.length && !shows.length;
  setView(h('div', { class: 't-page pp-page' },
    h('div', { class: 't-in' },
      h('div', { class: 't-top' }, h('button', { class: 't-back', type: 'button', onclick: backOrHome }, '\u2039 Back')),
      h('div', { class: 'pp-head' }, av,
        h('div', { class: 'pp-info' }, h('h1', { dir: 'auto' }, per.name), per.known ? h('div', { class: 'pp-known' }, per.known) : null, bio,
          h('div', { class: 'hbtns' },
            movies.length ? h('button', { class: 'pill', type: 'button', onclick: jump('pp-movies') }, 'Movies \u00b7 ' + movies.length) : null,
            shows.length ? h('button', { class: 'pill', type: 'button', onclick: jump('pp-shows') }, 'TV shows \u00b7 ' + shows.length) : null,
            per.id ? h('a', { class: 'pill ghost', href: 'https://www.imdb.com/name/' + per.id + '/', target: '_blank', rel: 'noopener noreferrer' }, 'IMDb') : null))),
      empty ? h('div', { class: 'empty' }, h('p', null, 'No movies or shows were found for ' + per.name + ' yet.')) : null,
      section('Movies', movies, 'pp-movies'), section('TV Shows', shows, 'pp-shows'))));
};
