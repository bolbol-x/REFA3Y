/* My Library (your own videos), the folder chooser, and the video-cache panel for Settings. */
const fmtSize = (b) => b >= 1e9 ? (b / 1e9).toFixed(1) + ' GB' : b >= 1e6 ? Math.round(b / 1e6) + ' MB' : Math.max(1, Math.round(b / 1e3)) + ' KB';

// ---------------------------------------------------------------- folder chooser (browses the PC that runs REFA3Y)
function openFolderPicker(o) {
  const root = document.getElementById('modal-root');
  let cur = '';
  const pathIn = h('input', { type: 'text', 'aria-label': 'Folder path', placeholder: 'Type or pick a folder path' });
  const list = h('div', { class: 'fp-list' });
  const sc = h('div', { class: 'fp-sc' });
  const msg = h('div', { class: 'x-hint' });
  const close = () => { box.remove(); document.removeEventListener('keydown', onKey); };
  const onKey = (e) => { if (e.key === 'Escape') close(); };
  const ok = h('button', { class: 'pill red', type: 'button', onclick: async () => {
    const p = pathIn.value.trim(); if (!p) { msg.className = 'x-hint err'; msg.textContent = 'Pick a folder first.'; return; }
    ok.disabled = true;
    try { await o.onPick(p); close(); } catch (e) { msg.className = 'x-hint err'; msg.textContent = '✖ ' + e.message; ok.disabled = false; }
  } }, o.confirm || 'Use this folder');
  async function go(p) {
    try {
      const r = await api('/api/fs/list' + (p ? '?path=' + encodeURIComponent(p) : ''));
      cur = r.path; pathIn.value = r.path; msg.className = 'x-hint'; msg.textContent = '';
      sc.replaceChildren(...(r.shortcuts || []).map(s => h('button', { type: 'button', class: 'fp-chip', onclick: () => go(s.path) }, s.name)));
      const rows = [];
      if (r.path) rows.push(h('button', { type: 'button', class: 'fp-row up', onclick: () => go(r.parent || '') }, '⬑  Up'));
      for (const d of r.dirs) rows.push(h('button', { type: 'button', class: 'fp-row', onclick: () => go(d.path), ondblclick: () => go(d.path) }, h('span', { class: 'fp-ico' }, '📁'), d.name));
      if (!r.dirs.length) rows.push(h('div', { class: 'x-hint', style: 'padding:10px' }, 'No sub-folders here. Press “' + (o.confirm || 'Use this folder') + '” to choose this one.'));
      list.replaceChildren(...rows);
    } catch (e) { msg.className = 'x-hint err'; msg.textContent = '✖ ' + e.message; }
  }
  pathIn.addEventListener('keydown', (e) => { if (e.key === 'Enter') go(pathIn.value.trim()); });
  const box = h('div', { class: 'x-modal', onclick: (e) => { if (e.target === box) close(); } },
    h('div', { class: 'x-box fp-box' }, h('h2', null, o.title || 'Choose a folder'),
      o.hint ? h('div', { class: 'x-hint' }, o.hint) : null, sc, pathIn, list, msg,
      h('div', { class: 'row', style: 'justify-content:flex-end;margin-top:12px' }, h('button', { type: 'button', onclick: close }, 'Cancel'), ok)));
  document.addEventListener('keydown', onKey); root.append(box); go(o.start || '');
}

// ---------------------------------------------------------------- library pages
function libTypeHash(it) {
  return it.imdb ? hashOf('title', { imdb: it.imdb, q: it.title, year: it.year || '', t: it.type === 'series' ? 'tv' : 'movie' }) : hashOf('libitem', { id: it.id });
}
function libCard(it) {
  const poster = h('div', { class: 'poster', style: 'background:' + colorFor(it.title) }, h('div', { class: 'ph' }, it.title));
  if (it.poster) { const img = h('img', { loading: 'lazy', alt: '', referrerpolicy: 'no-referrer', src: it.poster }); img.addEventListener('error', () => img.remove()); poster.append(img); }
  const sub = it.type === 'series' ? it.files.length + (it.files.length === 1 ? ' episode' : ' episodes') : (it.year || 'Movie') + (it.files.length > 1 ? ' · ' + it.files.length + ' files' : '');
  return h('a', { class: 'card', href: libTypeHash(it) }, poster, h('div', { class: 't' }, it.title), h('div', { class: 's' }, sub));
}
pages.library = async function (_p, token) {
  setView(loading());
  let L;
  const fetchLib = async () => { L = await api('/api/library'); };
  try { await fetchLib(); } catch (e) { setView(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const body = h('div');
  const paint = () => {
    const folders = L.folders.map(f => h('div', { class: 'lib-folder' }, h('span', { class: 'fp-ico' }, '📁'), h('span', { class: 'grow', dir: 'auto' }, f),
      h('button', { class: 'danger', type: 'button', onclick: async () => { if (!confirm('Stop showing “' + f + '” in the library? Your files are not deleted.')) return; try { await post('/api/library/folders/remove', { path: f }); } catch (e) { toast(e.message, 'err'); } await refresh(); } }, 'Remove')));
    const grid = L.items.length ? h('div', { class: 'grid' }, L.items.map(libCard))
      : h('div', { class: 'empty' }, L.scanning ? h('div', null, h('span', { class: 'spinner' }), ' Looking through your folders…')
        : L.folders.length ? 'No videos found in your folders yet. Supported: mp4, mkv, avi, mov, webm and more.'
        : h('div', null, h('h2', null, 'Your own movies and shows'), h('p', { class: 'muted' }, 'Add a folder from this PC and REFA3Y shows its videos here with posters and details. Every phone, tablet and TV that opens REFA3Y can watch them.')));
    body.replaceChildren(L.folders.length ? h('div', { class: 'panel' }, h('div', { class: 'muted small' }, 'Folders in your library' + (L.scanning ? ' — scanning…' : '')), ...folders) : '', grid);
  };
  async function refresh() { await fetchLib(); if (token !== renderToken) return; paint(); if (L.scanning) setTimeout(() => { if (token === renderToken) refresh().catch(() => { }); }, 2500); }
  const add = h('button', { class: 'pill red', type: 'button', onclick: () => openFolderPicker({
    title: 'Add media', confirm: 'Add this folder', start: '',
    hint: 'Pick a folder with your movies or shows (sub-folders are included). Name files like “Inception (2010).mkv” or “Show Name S01E02.mp4” so they are recognised.',
    onPick: async (p) => { await post('/api/library/folders/add', { path: p }); toast('Folder added — scanning', 'ok'); refresh(); }
  }) }, '+ Add media');
  const rescan = h('button', { type: 'button', onclick: async () => { try { await post('/api/library/rescan', {}); toast('Scanning…'); refresh(); } catch (e) { toast(e.message, 'err'); } } }, '↻ Rescan');
  setView(h('div', { class: 'x-head' }, h('h1', null, 'My Library'), h('div', { class: 'row' }, rescan, add)), body);
  paint(); if (L.scanning) setTimeout(() => { if (token === renderToken) refresh().catch(() => { }); }, 2500);
};
pages.libitem = async function (p, token) {
  setView(loading());
  let L; try { L = await api('/api/library'); } catch (e) { setView(h('div', { class: 'empty err' }, e.message)); return; }
  if (token !== renderToken) return;
  const it = L.items.find(x => x.id === p.get('id'));
  if (!it) { setView(h('div', { class: 'empty' }, 'That item is not in the library any more. ', h('a', { href: '#/library' }, 'Back to My Library'))); return; }
  const eps = it.files.map(f => ({ name: it.type === 'series' ? 'S' + (f.season || 1) + '·E' + (f.episode || 0) : f.name, data: f.id, season: f.season || 1, episode: f.episode || 0 }));
  const play = (i) => {
    const f = it.files[i];
    SS.set('player', { ext: 'library', data: f.id, url: '', title: it.type === 'series' ? it.title + ' — ' + eps[i].name : it.title, poster: it.poster || '', back: '#/libitem?id=' + it.id,
      idx: i, episodes: it.type === 'series' ? eps : null, seriesTitle: it.title, year: it.year || '' });
    location.hash = '#/player';
  };
  const rows = it.files.map((f, i) => h('div', { class: 'lib-file' },
    h('div', { class: 'grow' }, h('b', { dir: 'auto' }, it.type === 'series' ? 'Season ' + (f.season || 1) + ' · Episode ' + (f.episode || '?') : f.name), h('div', { class: 'muted small', dir: 'auto' }, f.name + ' · ' + fmtSize(f.size))),
    h('button', { class: 'pill red', type: 'button', onclick: () => play(i) }, '▶ Play')));
  setView(h('div', { class: 'x-head' }, h('div', null, h('a', { href: '#/library', class: 'muted small' }, '‹ My Library'), h('h1', null, it.title + (it.year ? ' (' + it.year + ')' : ''))), ''),
    h('div', { class: 'panel' }, h('p', { class: 'muted small' }, 'No match was found online for this name, so there are no extra details. Rename the file like “Title (Year).mkv” and rescan to get a poster.'), ...rows));
};

// ---------------------------------------------------------------- Settings: video cache
function cachePanel() {
  const box = h('div', { class: 'panel' }, h('h2', null, '💾 Video cache'), h('div', { class: 'muted' }, 'Loading…'));
  let timer = 0;
  async function paint() {
    let c; try { c = await api('/api/cache'); } catch (e) { box.replaceChildren(h('h2', null, '💾 Video cache'), h('div', { class: 'msg err' }, e.message)); return; }
    if (!box.isConnected && timer) { clearTimeout(timer); return; }
    const set = async (o) => {
      try {
        const r = await post('/api/cache/settings', o);
        if (r && r.removed) toast(r.removed + ' saved video' + (r.removed > 1 ? 's were' : ' was') + ' removed to fit the new limit (least recently played first)', 'ok');
        if (r && r.note) toast(r.note, 'ok');
      } catch (e) { toast(e.message, 'err'); }
      paint();
    };
    const freeNeeded = c.limitGb ? c.limitGb * 1073741824 - c.used : 0;
    const driveWarn = c.limitGb && c.free < freeNeeded ? h('div', { class: 'msg warn small' }, 'The drive has only ' + fmtSize(c.free) + ' free. Choose a smaller limit or another folder, or saving stops when the drive is full.') : null;
    const en = h('input', { type: 'checkbox', checked: c.enabled });
    en.addEventListener('change', () => set({ enabled: en.checked }));
    const limitBtns = c.limits.map(g => h('button', { type: 'button', class: 'seg' + (g === c.limitGb ? ' on' : ''), onclick: () => set({ limitGb: g }) }, g === 0 ? 'No limit' : g + ' GB'));
    const limitB = c.limitGb * 1e9 * 1.0737;
    const pct = c.limitGb ? Math.min(100, Math.round(c.used * 100 / limitB)) : 0;
    const entries = c.entries.map(e => {
      const p = e.total ? Math.round(e.written * 100 / e.total) : 0;
      const state = e.complete ? 'Saved' : e.active ? 'Downloading ' + p + '%' : 'Partly saved ' + p + '%' + (e.error ? ' · ' + e.error : '');
      return h('div', { class: 'lib-file' },
        h('div', { class: 'grow' }, h('b', { dir: 'auto' }, e.name), h('div', { class: 'muted small' }, fmtSize(e.total) + ' · ' + state),
          e.complete ? null : h('div', { class: 'cbar' }, h('i', { style: 'width:' + p + '%' }))),
        e.complete ? h('button', { class: 'pill', type: 'button', onclick: () => { SS.set('player', { ext: 'library', data: 'cache:' + e.key, url: '', title: e.name.replace(/\.[a-z0-9]{2,4}$/i, ''), poster: '', back: '#/settings', idx: 0, episodes: null }); location.hash = '#/player'; } }, '▶ Play') : null,
        h('button', { class: 'danger', type: 'button', onclick: async () => { try { await post('/api/cache/delete', { key: e.key }); } catch (x) { toast(x.message, 'err'); } paint(); } }, 'Delete'));
    });
    const chooseDir = h('button', { type: 'button', onclick: () => openFolderPicker({
      title: 'Where should saved videos go?', confirm: 'Use this folder', start: c.dir,
      hint: 'Pick a folder with enough free space (an external or second drive is fine). Videos already saved in the old folder stay there.',
      onPick: async (p) => { const r = await post('/api/cache/settings', { dir: p }); toast(r && r.note ? r.note : 'Cache folder changed', 'ok'); paint(); }
    }) }, 'Choose folder…');
    box.replaceChildren(h('h2', null, '💾 Video cache'),
      h('label', { class: 'row' }, en, ' Save the videos I watch on this PC'),
      h('p', { class: 'muted small' }, 'While a video plays, REFA3Y keeps a copy; when you stop, the rest downloads in the background (never while something is playing). Next time the same file starts instantly — even from another provider’s link — and plays without internet. Streamed (HLS) videos are converted and saved as an MP4 once you stop watching. When the limit is reached, the least recently played videos are removed first. Everything saved is listed under Watched in the left menu.'),
      h('div', { class: 't-label' }, 'CACHE SIZE LIMIT'), h('div', { class: 'segs' }, limitBtns),
      h('div', { class: 'cusage' }, h('div', { class: 'cbar big' }, h('i', { style: 'width:' + (c.limitGb ? pct : Math.min(100, Math.round(c.used * 100 / Math.max(1, c.used + c.free)))) + '%' })),
        h('div', { class: 'muted small' }, fmtSize(c.used) + ' used' + (c.limitGb ? ' of ' + c.limitGb + ' GB' : ' (no limit)') + ' · ' + fmtSize(c.free) + ' free on that drive')),
      driveWarn,
      h('div', { class: 't-label', style: 'margin-top:12px' }, 'FOLDER'),
      h('div', { class: 'row' }, h('code', { class: 'grow', dir: 'auto' }, c.dir), chooseDir, c.customDir ? h('button', { type: 'button', onclick: () => set({ dir: '' }) }, 'Use default') : null),
      h('div', { class: 't-label', style: 'margin-top:12px' }, 'SAVED VIDEOS (' + c.entries.length + ')'),
      entries.length ? h('div', null, ...entries) : h('div', { class: 'muted small' }, 'Nothing saved yet. Play something and it will appear here.'),
      entries.length ? h('div', { class: 'row', style: 'margin-top:10px' }, h('button', { class: 'danger', type: 'button', onclick: async () => { if (!confirm('Delete all saved videos?')) return; try { await post('/api/cache/clear', {}); } catch (x) { toast(x.message, 'err'); } paint(); } }, 'Clear cache')) : null);
    if (c.entries.some(e => e.active || (!e.complete))) { clearTimeout(timer); timer = setTimeout(paint, 4000); }
  }
  paint();
  return box;
}


/** Settings panel: how to connect the LG TV (or any Jellyfin app) to REFA3Y, with a live list of what the TV asked for. */
function jellyfinPanel() {
  const box = h('div', { class: 'panel' }, h('h2', null, '📺 Jellyfin (LG TV, Android TV, phones…)'), h('div', { class: 'muted' }, 'Loading…'));
  let timer = 0;
  async function paint() {
    let j, eb = null; try { j = (await api('/api/jellyfin')).info; eb = await bg('/api/embeds/status'); } catch (e) { box.replaceChildren(h('h2', null, '📺 Jellyfin'), h('div', { class: 'msg err' }, e.message)); return; }
    if (!box.isConnected && timer) { clearInterval(timer); timer = 0; return; }
    const mainPort = ((j.addressOnMainPort || '').match(/:(\d+)$/) || [])[1] || '8787';
    const ips = (j.lan || []).map(x => x.split('|'));
    if (!ips.length) ips.push([(j.address || '').replace(/^http:\/\//, '').replace(/:\d+$/, ''), '']);
    // the web-UI port first: if this page opens from your phone, that port is already allowed through the firewall
    const addrs = ips.map(([ip, name]) => ({ url: 'http://' + ip + ':' + mainPort, name })).concat(ips.map(([ip, name]) => ({ url: 'http://' + ip + ':' + j.port, name })));
    const copy = (u) => h('button', { type: 'button', class: 'pill ghost', onclick: () => { try { navigator.clipboard.writeText(u); toast('Copied', 'ok'); } catch { } } }, 'Copy');
    const ago = (t) => { const s = Math.round((Date.now() - t) / 1000); return s < 60 ? s + ' s ago' : Math.round(s / 60) + ' min ago'; };
    const recent = (j.recent || []).slice(0, 12);
    box.replaceChildren(h('h2', null, '📺 Jellyfin (LG TV, Android TV, phones…)'),
      h('p', { class: 'muted' }, 'REFA3Y can pretend to be a Jellyfin server, so the Jellyfin app on your TV can browse and play your library and the REFA3Y catalogue.'),
      j.listenError ? h('div', { class: 'msg err' }, j.listenError) : null,
      h('div', { class: 'row', style: 'margin:6px 0 10px' },
        h('button', { class: 'primary', type: 'button', onclick: async (ev) => { const b = ev.currentTarget; b.disabled = true; try { const r = await post('/api/jellyfin/firewall', {}); toast(r.message, 'ok'); } catch (e) { toast(e.message, 'err'); } b.disabled = false; } }, '🛡 Allow phones & TVs through the Windows firewall'),
        h('span', { class: 'muted small' }, '“Connection cannot be established” on the Jellyfin app almost always means the firewall (or Wi-Fi guest isolation) stops the phone. Click this on the PC and accept the Windows prompt.')),
      h('ol', null,
        h('li', null, 'On the LG TV open the ', h('b', null, 'Jellyfin'), ' app and choose ', h('b', null, 'Add server'), '. It may find ', h('b', null, j.name), ' by itself' + (j.discovery ? '.' : ' (automatic discovery is off here).')),
        h('li', null, 'Otherwise type one of these addresses (with http://). Both ports work; try the first one first, then the others:'),
        ...addrs.map(a => h('div', { class: 'row', style: 'margin:4px 0' }, h('div', { class: 'biglan', style: 'font-size:clamp(1.1rem,3.5vw,1.5rem)' }, a.url), a.name ? h('span', { class: 'muted small' }, a.name) : null, copy(a.url))),
        h('li', null, 'Sign in as ', h('b', null, j.user), j.pinRequired ? ' with your REFA3Y PIN as the password.' : ' (leave the password empty).'),
        h('li', null, 'Libraries: My Library Movies / Shows (your files) and REFA3Y Movies / TV Shows (found live).')),
      h('h3', null, 'Is the TV reaching this PC?'),
      recent.length ? h('div', { class: 'small' }, recent.map(r => h('div', { class: 'muted', style: 'padding:2px 0' }, h('b', null, r.from), '  ', r.what.slice(0, 70), '  · ', ago(r.at)))) :
        h('p', { class: 'muted small' }, 'Nothing has asked yet. Try to connect from the TV now; requests show up here within seconds. If nothing appears: (1) open one of the addresses above in your phone browser (same Wi-Fi) - if it does not open, Windows Firewall or the router is blocking it. A firewall rule made only for port ' + mainPort + ' does not cover port ' + j.port + ': run in an Administrator Command Prompt  netsh advfirewall firewall add rule name="REFA3Y Jellyfin" dir=in action=allow protocol=TCP localport=' + j.port + ',' + mainPort + ' profile=private,public  and  netsh advfirewall firewall add rule name="REFA3Y Jellyfin discovery" dir=in action=allow protocol=UDP localport=7359 (also turn off "AP/client isolation" on guest Wi-Fi); (2) make sure the PC and TV are on the same network and you used the right address from the list.'),
      eb && eb.browser ? h('p', { class: 'muted small' }, '✅ Stream finder browser: ' + eb.browser) : h('p', { class: 'msg err small' }, 'No Edge or Chrome was found on this PC, so VidLink, VidSrc, 2Embed and the other embed servers cannot be played natively. Install Microsoft Edge or Google Chrome.'));
  }
  paint(); timer = setInterval(paint, 4000);
  return box;
}
