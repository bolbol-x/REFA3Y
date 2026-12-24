/* Watched: everything REFA3Y has saved on this PC while you watched (the video cache), with title, picture and progress. */
pages.watched = async function (_p, token) {
  const box = h('div');
  setView(h('div', { class: 'wt-page' }, box));
  let timer = 0;
  const alive = () => token === renderToken && box.isConnected;
  async function paint() {
    let c;
    try { c = await api('/api/cache'); } catch (e) { if (alive()) box.replaceChildren(h('h1', null, 'Watched'), h('div', { class: 'msg err' }, e.message)); return; }
    if (!alive()) return;
    const items = c.entries.slice();
    const done = items.filter(e => e.complete).length, busy = items.filter(e => !e.complete);
    const label = (e) => {
      const tv = e.type === 'tv' && e.season > 0;
      const title = e.title || e.name.replace(/\.[a-z0-9]{2,4}$/i, '').replace(/[._]+/g, ' ');
      const sub = tv ? 'S' + e.season + '\u00b7E' + e.episode + (e.epTitle && !/^episode\s*\d+$/i.test(e.epTitle) ? ' \u00b7 ' + e.epTitle : '') : (e.year || '');
      return { title, sub };
    };
    const play = (e) => {
      const l = label(e);
      SS.set('player', { ext: 'library', data: 'cache:' + e.key, url: '', title: l.title + (e.type === 'tv' && e.season > 0 ? ' \u2014 S' + e.season + '\u00b7E' + e.episode : ''), poster: e.poster && e.poster.length < 3000 ? e.poster : '', back: '#/watched', idx: 0, episodes: null });
      location.hash = '#/player';
    };
    const cards = items.map(e => {
      const l = label(e); const pct = e.complete ? 100 : (e.pct || 0);
      const poster = h('div', { class: 'poster', style: 'background:' + colorFor(l.title) }, h('div', { class: 'ph', dir: 'auto' }, l.title));
      if (e.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: e.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
      const state = e.complete ? 'Saved' : e.state === 'error' ? 'Could not save' : e.state === 'waiting' ? 'Saves when you stop watching' : e.active ? 'Saving ' + pct + '%' : 'Partly saved ' + pct + '%';
      poster.append(h('span', { class: 'wt-state ' + (e.complete ? 'ok' : e.state === 'error' ? 'bad' : 'busy') }, e.complete ? '\u2713 Saved' : state));
      if (!e.complete) poster.append(h('div', { class: 'wt-bar' }, h('i', { style: 'width:' + pct + '%' })));
      if (e.complete) poster.append(h('span', { class: 'wt-play' }, '\u25b6'));
      const del = h('button', { class: 'wt-del', type: 'button', title: 'Delete this saved video', 'aria-label': 'Delete', onclick: async (ev) => {
        ev.preventDefault(); ev.stopPropagation();
        if (!confirm('Delete \u201c' + l.title + '\u201d from this PC?')) return;
        try { await post('/api/cache/delete', { key: e.key }); } catch (x) { toast(x.message, 'err'); } paint();
      } }, '\u2715');
      const a = h('a', { class: 'card wt-card', href: '#/watched', onclick: (ev) => { ev.preventDefault(); if (e.complete) play(e); else toast(e.error ? 'Not saved yet: ' + e.error : state + '. It can be played from here once it is saved.', e.error ? 'err' : ''); } },
        poster, del, h('div', { class: 't', dir: 'auto' }, l.title), h('div', { class: 's' }, [l.sub, e.total ? fmtSize(e.total) : ''].filter(Boolean).join(' \u00b7 ')),
        !e.complete && e.error ? h('div', { class: 's wt-err' }, e.error) : null);
      return a;
    });
    const used = c.used || 0;
    box.replaceChildren(...[
      h('div', { class: 'wt-head' }, h('div', null, h('h1', null, 'Watched'),
        h('p', { class: 'muted' }, items.length ? done + ' saved on this PC \u00b7 ' + fmtSize(used) + ' used' + (busy.length ? ' \u00b7 ' + busy.length + ' still saving' : '') : 'Everything you watch is kept here, so it starts instantly next time and plays without internet.')),
        h('a', { class: 'pill ghost', href: '#/settings' }, 'Cache settings')),
      !c.enabled ? h('div', { class: 'msg err', style: 'margin:10px 0' }, 'Saving is turned off. Turn it on in Settings \u2192 Video cache to keep what you watch.') : null,
      items.length ? h('div', { class: 'grid' }, cards) : h('div', { class: 'empty' }, h('h2', null, 'Nothing saved yet'),
        h('p', null, 'Play any movie or episode. While it plays REFA3Y keeps a copy; once you stop, the rest is saved in the background. Saved videos show up here.'))].filter(Boolean));
    clearTimeout(timer);
    if (busy.some(e => e.active || e.state === 'waiting' || e.state === 'downloading')) timer = setTimeout(() => { if (alive()) paint(); }, 4000);
  }
  await paint();
};
