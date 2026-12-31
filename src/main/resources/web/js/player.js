/* CloudStreamPC media player: Netflix-style controls, volume boost (up to 300%), built-in captions (English / Arabic first).
 * Vanilla JS, no build step. Exposes window.CSPlayer.create(options). Loaded before app.js. */
'use strict';
(function () {
  // ------------------------------------------------------------------ small helpers
  const store = {
    get(k, d) { try { const v = localStorage.getItem(k); return v === null ? d : JSON.parse(v); } catch { return d; } },
    set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch { /* private mode */ } }
  };
  // ---- quality helpers BEGIN (pure functions, also tested outside the browser)
  /** Highest picture height this device wants: 'auto', '1080', '720' or '480'. Kept per browser. */
  const MAX_QUALITY = ['auto', '1080', '720', '480'];
  function maxQualityPref(store) { const v = String(store.get('cs.maxq', 'auto')); return MAX_QUALITY.includes(v) ? v : 'auto'; }
  /** The picture height a label says: "1080p", "720", "4K", "HD", "SD". 0 when it says nothing. */
  function heightOf(text) {
    const s = String(text || '');
    const m = /(\d{3,4})\s*p\b/i.exec(s) || /\b(2160|1440|1080|720|576|480|360)\b/.exec(s);
    if (m) return Number(m[1]);
    if (/\b(4k|uhd)\b/i.test(s)) return 2160;
    if (/\bhd\b/i.test(s)) return 720;
    if (/\bsd\b/i.test(s)) return 480;
    return 0;
  }
  /** Sources in the order to try them. With a limit: those at or under the limit come first (highest first), then the ones
   *  that say no height, then the ones above the limit (lowest first). Auto keeps the extension's own order. */
  function orderByQuality(list, max) {
    const items = (list || []).map((l, i) => ({ l, i, h: Math.max(heightOf(l && l.quality), heightOf(l && l.name)) }));
    if (!max || max === 'auto') return items.map((x) => x.l);
    const cap = Number(max);
    const under = items.filter((x) => x.h > 0 && x.h <= cap).sort((a, b) => (b.h - a.h) || (a.i - b.i));
    const unknown = items.filter((x) => !(x.h > 0));
    const over = items.filter((x) => x.h > cap).sort((a, b) => (a.h - b.h) || (a.i - b.i));
    return under.concat(unknown, over).map((x) => x.l);
  }
  /** HLS level to cap the automatic choice at: the highest level under the limit (the lowest one when all are above it). -1 = no cap. */
  function levelCapIndex(levels, max) {
    if (!max || max === 'auto' || !levels || !levels.length) return -1;
    const cap = Number(max);
    let best = -1, bestH = -1, low = -1, lowH = Infinity;
    levels.forEach((lv, i) => {
      const h = (lv && lv.height) || 0;
      if (h <= 0) return;
      if (h <= cap && h > bestH) { best = i; bestH = h; }
      if (h < lowH) { low = i; lowH = h; }
    });
    return best >= 0 ? best : low;
  }
  // ---- quality helpers END

  function mk(tag, cls, props, ...kids) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    for (const [k, v] of Object.entries(props || {})) {
      if (v === undefined || v === null || v === false) continue;
      if (k.startsWith('on') && typeof v === 'function') e.addEventListener(k.slice(2), v);
      else if (k === 'value' || k === 'checked' || k === 'disabled') e[k] = v;
      else e.setAttribute(k, v === true ? '' : v);
    }
    for (const kid of kids.flat(Infinity)) { if (kid === null || kid === undefined || kid === false) continue; e.append(kid instanceof Node ? kid : document.createTextNode(String(kid))); }
    return e;
  }
  const NS = 'http://www.w3.org/2000/svg';
  const PATHS = {
    play: 'M8 5v14l11-7z',
    pause: 'M6 19h4V5H6v14zm8-14v14h4V5h-4z',
    replay: 'M12 5V1L7 6l5 5V7c3.3 0 6 2.7 6 6s-2.7 6-6 6-6-2.7-6-6H4c0 4.4 3.6 8 8 8s8-3.6 8-8-3.6-8-8-8z',
    volHigh: 'M3 9v6h4l5 5V4L7 9H3zm13.5 3A4.5 4.5 0 0 0 14 7.97v8.05c1.48-.73 2.5-2.25 2.5-4.02zM14 3.23v2.06c2.89.86 5 3.54 5 6.71s-2.11 5.85-5 6.71v2.06c4.01-.91 7-4.49 7-8.77s-2.99-7.86-7-8.77z',
    volLow: 'M18.5 12A4.5 4.5 0 0 0 16 7.97v8.05c1.48-.73 2.5-2.25 2.5-4.02zM5 9v6h4l5 5V4L9 9H5z',
    volMute: 'M16.5 12A4.5 4.5 0 0 0 14 7.97v2.21l2.45 2.45c.03-.2.05-.41.05-.63zm2.5 0c0 .94-.2 1.82-.54 2.64l1.51 1.51A8.8 8.8 0 0 0 21 12c0-4.28-2.99-7.86-7-8.77v2.06c2.89.86 5 3.54 5 6.71zM4.27 3L3 4.27 7.73 9H3v6h4l5 5v-6.73l4.25 4.25c-.67.52-1.42.93-2.25 1.18v2.06a8.99 8.99 0 0 0 3.69-1.81L19.73 21 21 19.73l-9-9L4.27 3zM12 4L9.91 6.09 12 8.18V4z',
    fs: 'M7 14H5v5h5v-2H7v-3zm-2-4h2V7h3V5H5v5zm12 7h-3v2h5v-5h-2v3zM14 5v2h3v3h2V5h-5z',
    fsExit: 'M5 16h3v3h2v-5H5v2zm3-8H5v2h5V5H8v3zm6 11h2v-3h3v-2h-5v5zm2-11V5h-2v5h5V8h-3z',
    cc: 'M19 4H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V6a2 2 0 0 0-2-2zm-8 7H9.5v-.5h-2v3h2V13H11v1a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1v1zm7 0h-1.5v-.5h-2v3h2V13H18v1a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1v-4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1v1z',
    gear: 'M19.14 12.94c.04-.3.06-.61.06-.94s-.02-.64-.07-.94l2.03-1.58a.5.5 0 0 0 .12-.64l-1.92-3.32a.5.5 0 0 0-.61-.22l-2.39.96a7 7 0 0 0-1.62-.94l-.36-2.54a.5.5 0 0 0-.5-.42h-3.84a.5.5 0 0 0-.5.42l-.36 2.54c-.59.24-1.13.56-1.62.94l-2.39-.96a.5.5 0 0 0-.61.22L2.66 8.84a.5.5 0 0 0 .12.64l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.5.5 0 0 0-.12.64l1.92 3.32c.12.22.37.29.61.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.26.42.5.42h3.84c.24 0 .45-.18.5-.42l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.49 0 .61-.22l1.92-3.32a.5.5 0 0 0-.12-.64l-2.01-1.58zM12 15.6A3.6 3.6 0 1 1 12 8.4a3.6 3.6 0 0 1 0 7.2z',
    pip: 'M19 11h-8v6h8v-6zm4 8V4.98C23 3.88 22.1 3 21 3H3c-1.1 0-2 .88-2 1.98V19c0 1.1.9 2 2 2h18c1.1 0 2-.9 2-2zm-2 .02H3V4.97h18v14.05z',
    next: 'M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z',
    back: 'M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z',
    check: 'M9 16.2L4.8 12l-1.4 1.4L9 19 21 7l-1.4-1.4z',
    layers: 'M11.99 18.54l-7.37-5.73L3 14.07l9 7 9-7-1.63-1.27-7.38 5.74zM12 16l7.36-5.73L21 9l-9-7-9 7 1.63 1.27L12 16z',
    list: 'M3 13h2v-2H3v2zm0 4h2v-2H3v2zm0-8h2V7H3v2zm4 4h14v-2H7v2zm0 4h14v-2H7v2zM7 7v2h14V7H7z'
  };
  function icon(name, extra) {
    const s = document.createElementNS(NS, 'svg');
    s.setAttribute('viewBox', '0 0 24 24'); s.setAttribute('width', '24'); s.setAttribute('height', '24'); s.setAttribute('aria-hidden', 'true');
    s.setAttribute('focusable', 'false');
    const p = document.createElementNS(NS, 'path'); p.setAttribute('d', PATHS[name] || ''); p.setAttribute('fill', 'currentColor');
    if (extra === 'flip') p.setAttribute('transform', 'translate(24 0) scale(-1 1)');
    s.append(p);
    return s;
  }
  function skipIcon(dir) {   // circular arrow with "10" in it
    const s = icon('replay', dir > 0 ? 'flip' : '');
    const t = document.createElementNS(NS, 'text');
    t.setAttribute('x', '12'); t.setAttribute('y', '15.6'); t.setAttribute('text-anchor', 'middle'); t.setAttribute('font-size', '7.2');
    t.setAttribute('font-weight', '700'); t.setAttribute('fill', 'currentColor'); t.setAttribute('font-family', 'Arial,sans-serif');
    t.textContent = '10'; s.append(t); return s;
  }
  function setIcon(btn, name) { btn.replaceChildren(icon(name)); }
  const clamp = (v, a, b) => Math.min(b, Math.max(a, v));
  function fmt(t) {
    if (!isFinite(t) || t < 0) t = 0; t = Math.floor(t);
    const s = t % 60, m = Math.floor(t / 60) % 60, hr = Math.floor(t / 3600);
    const p = (n) => String(n).padStart(2, '0');
    return hr ? hr + ':' + p(m) + ':' + p(s) : m + ':' + p(s);
  }
  function sameOrigin(u) { try { return new URL(u, location.href).origin === location.origin; } catch { return true; } }
  function safePlay(v) { try { const r = v.play(); if (r && r.catch) r.catch(() => { }); } catch { /* not allowed / not implemented */ } }

  // ------------------------------------------------------------------ captions: parsing
  const TIME = /((?:\d+:)?\d{1,2}:\d{2}(?:[.,]\d{1,3})?)\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}(?:[.,]\d{1,3})?)/;
  function tsec(s) {
    const p = s.replace(',', '.').split(':').map(Number);
    return p.length === 3 ? p[0] * 3600 + p[1] * 60 + p[2] : p[0] * 60 + p[1];
  }
  /** SRT or WebVTT text -> [{s,e,t}] sorted by start. */
  function parseCues(text) {
    const cues = [];
    const blocks = String(text || '').replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n').split(/\n{2,}/);
    for (const b of blocks) {
      const lines = b.split('\n');
      let i = lines.findIndex((l) => TIME.test(l));
      if (i < 0 || /^(NOTE|STYLE|REGION)\b/.test(lines[0])) continue;
      const m = TIME.exec(lines[i]);
      const body = lines.slice(i + 1).join('\n').trim();
      if (!body) continue;
      const s = tsec(m[1]), e = tsec(m[2]);
      if (isFinite(s) && isFinite(e) && e > s) cues.push({ s, e, t: body });
    }
    cues.sort((a, b) => a.s - b.s);
    return cues;
  }
  /** Cue text -> DOM. Only <i>, <b>, <u> are honoured, everything else is plain text, so a caption file can never inject markup. */
  function cueNode(text) {
    const root = document.createDocumentFragment();
    const clean = text.replace(/\{\\[^}]*\}/g, '').replace(/<\/?(?!i>|b>|u>|\/i>|\/b>|\/u>)[^>]*>/gi, '').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&').replace(/&nbsp;/g, ' ');
    for (const line of clean.split('\n')) {
      const row = mk('div', 'cs-line'); row.setAttribute('dir', 'auto');
      const span = mk('span', 'cs-cue');
      let cur = span; const stack = [];
      for (const tok of line.split(/(<\/?[ibu]>)/i)) {
        const m = /^<(\/?)([ibu])>$/i.exec(tok);
        if (!m) { if (tok) cur.append(document.createTextNode(tok)); continue; }
        if (m[1]) { if (stack.length) cur = stack.pop(); }
        else { const n = mk(m[2].toLowerCase()); cur.append(n); stack.push(cur); cur = n; }
      }
      if (span.textContent.trim()) { row.append(span); root.append(row); }
    }
    return root;
  }
  function decodeBytes(buf, preferArabic) {
    try { return new TextDecoder('utf-8', { fatal: true }).decode(buf); } catch { /* not UTF-8 */ }
    for (const enc of [preferArabic ? 'windows-1256' : 'windows-1252', 'windows-1256']) { try { return new TextDecoder(enc).decode(buf); } catch { /* unknown label */ } }
    return new TextDecoder().decode(buf);
  }
  const LANGS = { en: 'English', ar: 'Arabic' };
  function langKey(s) {
    s = String(s || '').toLowerCase();
    if (/^(ar|ara|arb)\b|arab|عرب/.test(s)) return 'ar';
    if (/^(en|eng)\b|engl|إنج|انج/.test(s)) return 'en';
    return '';
  }
  function langName(s) { const k = langKey(s); return k ? LANGS[k] : (s || 'Unknown'); }

  // ------------------------------------------------------------------ the player
  function create(options) {
    const o = Object.assign({
      title: '', poster: '', meta: {}, onBack() { }, onNext: null, nextLabel: '',
      getJson: null, getText: null, onError() { }, onSourceChange() { }, servers: null, serverId: '', onServer: null
    }, options || {});
    const cleanups = [];
    const on = (t, ev, fn, opt) => { t.addEventListener(ev, fn, opt); cleanups.push(() => t.removeEventListener(ev, fn, opt)); };

    // ---------- DOM
    const video = mk('video', 'cs-video', { playsinline: true, preload: 'auto' });
    video.setAttribute('webkit-playsinline', '');
    if (o.poster) video.poster = o.poster;
    const root = mk('div', 'cs-player', { tabindex: '0', role: 'region', 'aria-label': 'Video player' });
    const ccBox = mk('div', 'cs-cc'); ccBox.setAttribute('aria-live', 'off');
    const spinner = mk('div', 'cs-spinner'); spinner.append(mk('span'));
    const flash = mk('div', 'cs-flash');
    const osd = mk('div', 'cs-osd');
    const errBox = mk('div', 'cs-err');
    const statusEl = mk('div', 'cs-status');   // "Finding the stream…" while a server is being asked
    const upNext = mk('div', 'cs-upnext');

    const btn = (cls, label, ic, fn) => { const b = mk('button', 'cs-btn ' + cls, { type: 'button', 'aria-label': label, title: label, onclick: fn }); if (ic) b.append(ic); return b; };
    const bBack = btn('cs-back', 'Back', icon('back'), () => o.onBack());
    const kickEl = mk('div', 'cs-kicker', { dir: 'auto' }), nameEl = mk('div', 'cs-name', { dir: 'auto' });
    const titleEl = mk('div', 'cs-title', null, kickEl, nameEl);
    function paintTitle(t) {   // "Show — Episode" becomes a small show name over a big episode name
      t = String(t || ''); const m = t.split(/\s+[—–]\s+|\s+-\s+/);
      if (m.length > 1) { kickEl.textContent = m[0]; kickEl.hidden = false; nameEl.textContent = m.slice(1).join(' — '); }
      else { kickEl.textContent = ''; kickEl.hidden = true; nameEl.textContent = t; }
    }
    paintTitle(o.title);
    const top = mk('div', 'cs-top', null, bBack, titleEl);

    const bBig = mk('button', 'cs-big', { type: 'button', 'aria-label': 'Play' }, icon('play'));
    const seekBuf = mk('div', 'cs-buf'), seekPlayed = mk('div', 'cs-played'), seekThumb = mk('div', 'cs-thumb'), seekTip = mk('div', 'cs-tip', null, '0:00');
    const seek = mk('div', 'cs-seek', { role: 'slider', tabindex: '-1', 'aria-label': 'Seek' }, mk('div', 'cs-track', null, seekBuf, seekPlayed), seekThumb, seekTip);

    const bPlay = btn('', 'Play (k)', icon('play'), () => toggle());
    const bBack10 = btn('cs-hide-sm', 'Back 10 seconds (j)', skipIcon(-1), () => skip(-10));
    const bFwd10 = btn('cs-hide-sm', 'Forward 10 seconds (l)', skipIcon(1), () => skip(10));
    const bMute = btn('', 'Mute (m)', icon('volHigh'), () => toggleMute());
    const vol = mk('input', 'cs-vol', { type: 'range', min: '0', max: '300', step: '1', value: '100', 'aria-label': 'Volume (up to 300%)' });
    const volLabel = mk('span', 'cs-vollabel', null, '100%');
    const volWrap = mk('div', 'cs-volwrap', null, bMute, mk('div', 'cs-volslide', null, vol), volLabel);
    const tElapsed = mk('div', 'cs-t cs-t-l', null, '0:00'), tRemain = mk('div', 'cs-t cs-t-r', null, '0:00');
    const bCBack = btn('cs-cskip left', 'Back 10 seconds (j)', skipIcon(-1), () => skip(-10));
    const bCFwd = btn('cs-cskip right', 'Forward 10 seconds (l)', skipIcon(1), () => skip(10));
    const bNext = o.onNext ? btn('', o.nextLabel ? 'Next: ' + o.nextLabel + ' (n)' : 'Next episode (n)', icon('next'), () => o.onNext()) : null;
    const hasServers = !!(o.servers && o.servers.length > 1 && o.onServer);
    const bSrv = hasServers ? btn('cs-srv', 'Servers', icon('layers'), () => togglePanel('srv')) : null;
    if (bSrv) bSrv.append(mk('span', 'cs-srvl', null, 'Servers'));
    const bCC = btn('', 'Subtitles (c)', icon('cc'), () => togglePanel('cc'));
    const bSet = btn('', 'Settings', icon('gear'), () => togglePanel('set'));
    const bSrc = btn('', 'Sources, scraper health and play elsewhere', icon('list'), () => togglePanel('src'));
    const bPip = (document.pictureInPictureEnabled || video.webkitSetPresentationMode) ? btn('cs-hide-sm', 'Picture in picture', icon('pip'), () => togglePip()) : null;
    const bFs = btn('', 'Fullscreen (f)', icon('fs'), () => toggleFs());
    const bar = mk('div', 'cs-bar', null, volWrap, bNext, mk('div', 'cs-sp'), bSrv, bCC, bSrc, bSet, bPip, bFs);
    const bottom = mk('div', 'cs-bottom', null, mk('div', 'cs-seekrow', null, tElapsed, seek, tRemain), bar);
    const panel = mk('div', 'cs-panel'); panel.hidden = true;
    const skipIntro = mk('button', 'cs-pill cs-skip', { type: 'button', 'aria-label': 'Skip the intro (about 85 seconds)' }, 'Skip intro \u203a'); skipIntro.hidden = true;
    const helpBox = mk('div', 'cs-help'); helpBox.hidden = true;
    root.append(video, ccBox, spinner, statusEl, flash, bCBack, bBig, bCFwd, top, bottom, panel, osd, upNext, skipIntro, helpBox, errBox);

    // ---------- state
    let links = [], subsFromSource = [], cur = -1, hls = null, forcedProxy = false, destroyed = false;
    const triedSources = new Set();
    let raf = 0, dragging = false, dragTime = 0, idleTimer = 0, panelKind = '', lastBufDraw = 0, lastTimeText = '', osdTimer = 0, spinTimer = 0;
    let volume = clamp(store.get('cs.vol', 1), 0, 3), muted = !!store.get('cs.muted', false);
    let ctx = null, gain = null, graph = false, boostBusy = null;
    let track = null, lastActiveKey = '', cueIdx = 0, subOffset = 0;
    let subStyle = Object.assign({ size: 1, bg: 'outline', color: '#ffffff' }, store.get('cs.sub.style', {}));
    let online = null, onlineQuery = '', onlineBusy = false, onlineErr = '', expandOnline = false;
    let wakeLock = null, endedTimer = 0, loadWatch = 0;

    // ---------- OSD / flash
    function say(msg) {
      osd.textContent = msg; osd.classList.add('on'); clearTimeout(osdTimer);
      osdTimer = setTimeout(() => osd.classList.remove('on'), 1200);
    }
    function flashIcon(name, side) {
      flash.className = 'cs-flash'; flash.replaceChildren(name === 'skip-b' ? skipIcon(-1) : name === 'skip-f' ? skipIcon(1) : icon(name));
      if (side) flash.classList.add(side);
      void flash.offsetWidth; flash.classList.add('go');
    }

    // ---------- playback basics
    const paused = () => video.paused || video.ended;
    function toggle(silent) {
      if (video.ended) { video.currentTime = 0; }
      if (video.paused || video.ended) { safePlay(video); if (!silent) flashIcon('play'); } else { try { video.pause(); } catch { } if (!silent) flashIcon('pause'); }
    }
    function skip(d, side) {
      const dur = video.duration;
      let t = (video.currentTime || 0) + d;
      t = isFinite(dur) ? clamp(t, 0, Math.max(0, dur - 0.25)) : Math.max(0, t);
      try { video.currentTime = t; } catch { }
      flashIcon(d < 0 ? 'skip-b' : 'skip-f', side || (d < 0 ? 'left' : 'right'));
      showControls(); draw();
    }
    function seekTo(t) { const dur = video.duration; try { video.currentTime = isFinite(dur) ? clamp(t, 0, dur) : Math.max(0, t); } catch { } }
    function setSpeed(r) { video.playbackRate = r; store.set('cs.speed', r); say('Speed ' + r + '×'); if (panelKind) renderPanel(); }
    function toggleFs() {
      const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
      if (fsEl) { (document.exitFullscreen || document.webkitExitFullscreen).call(document); return; }
      const req = root.requestFullscreen || root.webkitRequestFullscreen;
      if (req) {
        const r = req.call(root);
        if (r && r.then) r.then(() => { try { screen.orientation && screen.orientation.lock && screen.orientation.lock('landscape').catch(() => { }); } catch { } }).catch(() => { });
      } else if (video.webkitEnterFullscreen) video.webkitEnterFullscreen();   // iPhone Safari: native player takes over
    }
    function togglePip() {
      try {
        if (document.pictureInPictureElement) document.exitPictureInPicture();
        else if (video.requestPictureInPicture) video.requestPictureInPicture();
        else if (video.webkitSetPresentationMode) video.webkitSetPresentationMode(video.webkitPresentationMode === 'picture-in-picture' ? 'inline' : 'picture-in-picture');
      } catch { /* not allowed */ }
    }
    on(document, 'fullscreenchange', onFsChange); on(document, 'webkitfullscreenchange', onFsChange);
    function onFsChange() {
      const fs = document.fullscreenElement === root || document.webkitFullscreenElement === root;
      root.classList.toggle('cs-fs', fs); setIcon(bFs, fs ? 'fsExit' : 'fs'); fitCaptions();
      if (!fs) { try { screen.orientation && screen.orientation.unlock && screen.orientation.unlock(); } catch { } }
    }

    // ---------- volume + boost (WebAudio gain; needs a same-origin source, so direct links are re-routed through the PC relay on demand)
    function applyVolume() {
      const eff = muted ? 0 : volume;
      video.volume = clamp(Math.min(1, eff), 0, 1);
      if (gain) gain.gain.value = eff > 1 ? eff : 1;
      vol.value = String(Math.round(volume * 100));
      vol.style.setProperty('--p', (volume / 3 * 100) + '%');
      vol.classList.toggle('boost', volume > 1);
      volLabel.textContent = (muted ? 0 : Math.round(volume * 100)) + '%';
      volLabel.classList.toggle('boost', volume > 1 && !muted);
      setIcon(bMute, muted || volume === 0 ? 'volMute' : volume < 0.5 ? 'volLow' : 'volHigh');
      bMute.setAttribute('aria-label', muted ? 'Unmute (m)' : 'Mute (m)');
    }
    async function enableBoost() {
      if (graph) { if (ctx && ctx.state === 'suspended') ctx.resume().catch(() => { }); return true; }
      if (boostBusy) return boostBusy;
      boostBusy = (async () => {
        const AC = window.AudioContext || window.webkitAudioContext;
        if (!AC) { say('Volume boost is not supported by this browser'); return false; }
        const l = links[cur];
        const viaMse = !!hls;   // hls.js plays through a same-origin blob, so segments already had to be CORS-clean
        if (l && !sameOrigin(srcUrl(l)) && !viaMse) {
          say('Switching to the PC relay for volume boost…');
          await loadLink(cur, { keepTime: true, proxy: true, silentFail: true });
        }
        try {
          ctx = new AC();
          const src = ctx.createMediaElementSource(video);
          gain = ctx.createGain();
          const comp = ctx.createDynamicsCompressor();   // soft limiter so boosted peaks don't crackle
          comp.threshold.value = -4; comp.knee.value = 8; comp.ratio.value = 10; comp.attack.value = 0.004; comp.release.value = 0.2;
          src.connect(gain); gain.connect(comp); comp.connect(ctx.destination);
          graph = true; applyVolume();
          if (ctx.state === 'suspended') ctx.resume().catch(() => { });
          return true;
        } catch (e) { say('Volume boost is not available for this video'); try { o.onError('Volume boost failed: ' + (e && e.message || e)); } catch { } return false; }
      })();
      const r = await boostBusy; boostBusy = null; return r;
    }
    function setVolume(v, quiet) {
      volume = clamp(v, 0, 3);
      if (volume > 0 && muted) muted = false;
      store.set('cs.vol', volume); store.set('cs.muted', muted);
      if (volume > 1) { enableBoost().then((ok) => { if (!ok) { volume = 1; applyVolume(); } }); }
      applyVolume();
      if (!quiet) say('Volume ' + Math.round(volume * 100) + '%' + (volume > 1 ? ' (boost)' : ''));
    }
    function toggleMute() { muted = !muted; store.set('cs.muted', muted); applyVolume(); say(muted ? 'Muted' : 'Volume ' + Math.round(volume * 100) + '%'); }
    on(vol, 'input', () => setVolume(Number(vol.value) / 100, true));
    on(vol, 'change', () => say('Volume ' + Math.round(volume * 100) + '%' + (volume > 1 ? ' (boost)' : '')));

    // ---------- loading a link
    function srcUrl(l, forceProxy) {
      if ((forceProxy || forcedProxy) && !l.proxied && l.direct) return '/api/proxy?url=' + encodeURIComponent(l.direct);
      return l.url;
    }
    function destroyHls() { if (hls) { try { hls.destroy(); } catch { } hls = null; } }
    function showError(msg, withActions) {
      errBox.replaceChildren(mk('div', 'cs-errmsg', null, '⚠️ ' + msg));
      const acts = mk('div', 'cs-erracts');
      if (withActions && cur >= 0) acts.append(mk('button', 'cs-pill', { type: 'button', onclick: () => loadLink(cur, { keepTime: true }) }, 'Retry'));
      if (withActions && cur >= 0 && !curTc && links[cur] && links[cur].type !== 'dash') acts.append(mk('button', 'cs-pill', { type: 'button', onclick: () => loadLink(cur, { transcode: true, keepTime: true }) }, 'Compatibility mode'));
      if (hasServers) acts.append(mk('button', 'cs-pill', { type: 'button', onclick: () => togglePanel('srv') }, 'Try another server'));
      if (withActions) acts.append(mk('button', 'cs-pill', { type: 'button', onclick: () => togglePanel('src') }, 'Sources & play elsewhere'));
      if (withActions && links.length > 1) acts.append(mk('button', 'cs-pill', { type: 'button', onclick: () => loadLink((cur + 1) % links.length) }, 'Try another source'));
      acts.append(mk('button', 'cs-pill ghost', { type: 'button', onclick: () => o.onBack() }, '← Back'));
      errBox.append(acts); errBox.classList.add('on'); root.classList.add('cs-showerr'); setSpin(false);
    }
    function hideError() { errBox.classList.remove('on'); root.classList.remove('cs-showerr'); }
    function fail(msg, l, extra, silent) {
      try { o.onError(msg, Object.assign({ link: l && l.url, type: l && l.type, quality: l && l.quality || '', viaProxy: !!(l && l.proxied) || forcedProxy }, extra || {})); } catch { }
      if (silent) return;
      triedSources.add(cur);
      const nxt = links.findIndex((_, i) => !triedSources.has(i));
      if (nxt >= 0) { say('This source failed — trying another one'); loadLink(nxt); }
      else showError(msg, true);
    }
    // ---------- compatibility mode: the PC converts MKV / HEVC / Dolby / DTS to H.264 + AAC (ffmpeg) and serves it as HLS
    let curTc = false, tcQ = Number(store.get('cs.tcq', 1080)) || 1080, audioTimer = 0;
    const pinNow = () => { try { return (o.getPin && o.getPin()) || ''; } catch { return ''; } };
    const cfetch = (path, init) => fetch(path, Object.assign({ headers: pinNow() ? { 'X-PIN': pinNow() } : {} }, init || {})).then((r) => r.json());
    function tcUrl(l) {
      const px = l.url.startsWith('/api/proxy?') ? new URLSearchParams(l.url.split('?')[1]) : null;
      const p = new URLSearchParams({ url: px ? px.get('url') : (l.direct || l.url), h: px ? (px.get('h') || '') : '', q: String(tcQ) });
      if (pinNow()) p.set('pin', pinNow());
      return '/api/transcode/playlist.m3u8?' + p.toString();
    }
    function needsCompat(l) {
      if (!l || l.type === 'hls' || l.type === 'dash') return false;
      const u = l.url || '';
      if (/\.mkv(\W|$)/i.test(u) && !video.canPlayType('video/x-matroska')) return true;
      let dec = u; try { dec = decodeURIComponent(u); } catch { }
      if (/(hevc|x265|h\.?265)/i.test(dec.replace(/%[0-9a-f]{2}/gi, ' ')) && !video.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"')) return true;
      return false;
    }
    function showNote(msg) {
      errBox.replaceChildren(mk('div', 'cs-errmsg', null, '⏳ ' + msg), mk('div', 'cs-erracts', null, mk('button', 'cs-pill ghost', { type: 'button', onclick: () => o.onBack() }, '← Back')));
      errBox.classList.add('on'); root.classList.add('cs-showerr'); setSpin(false);
    }
    /** Make sure ffmpeg exists (Windows: unpacked from the bundled copy). Resolves true when conversion is possible. */
    async function prepareCompat(i) {
      cur = i; destroyHls(); clearTimeout(loadWatch);
      try {
        let st = await cfetch('/api/transcode/status');
        if (!st.ffmpeg) {
          await cfetch('/api/transcode/install', { method: 'POST', headers: Object.assign({ 'Content-Type': 'application/json' }, pinNow() ? { 'X-PIN': pinNow() } : {}), body: '{}' });
          for (let n = 0; n < 900 && !destroyed && cur === i; n++) {
            st = await cfetch('/api/transcode/status');
            if (st.ffmpeg) break;
            if (st.error && !st.installing) throw new Error(st.error);
            showNote('Preparing compatibility mode…');
            await new Promise((r) => setTimeout(r, 1000));
          }
        }
        hideError();
        return !!st.ffmpeg && !destroyed && cur === i;
      } catch (e) {
        try { o.onError('Compatibility mode unavailable: ' + (e.message || e), { link: links[i] && links[i].url, type: 'transcode' }); } catch { }
        say('Compatibility mode could not be set up'); hideError();
        return false;
      }
    }
    function checkAudioSoon() {
      clearTimeout(audioTimer);
      if (curTc || cur < 0) return;
      const at = cur;
      audioTimer = setTimeout(() => {
        if (destroyed || cur !== at || curTc || video.paused || video.muted || video.currentTime < 1.5) return;
        const silent = video.mozHasAudio === false || (typeof video.webkitAudioDecodedByteCount === 'number' && video.webkitAudioDecodedByteCount === 0);
        if (silent) { say('This sound format isn’t supported by the browser — switching to compatibility mode'); loadLink(cur, { transcode: true, keepTime: true }); }
      }, 3500);
    }

    function loadLink(i, opt) {
      opt = opt || {};
      const l0 = links[i];
      if (l0 && !opt._ready && (opt.transcode || (!opt.noCompat && needsCompat(l0)))) {
        const keep = opt.keepTime ? (video.currentTime || 0) : (opt.startAt || 0);
        const wasP = opt.keepTime ? !video.paused : true;
        return prepareCompat(i).then((ok) => loadLink(i, Object.assign({}, opt, { keepTime: false, startAt: keep, _wasPlaying: wasP, _ready: true, transcode: ok, noCompat: !ok })));
      }
      return new Promise((resolve) => {
        const l = links[i]; if (!l) return resolve(false);
        const tc = !!opt.transcode; curTc = tc; clearTimeout(audioTimer);
        const resumeAt = opt.keepTime ? (video.currentTime || 0) : (opt.startAt || 0);
        const wasPlaying = opt._wasPlaying !== undefined ? opt._wasPlaying : (opt.keepTime ? !video.paused : true);
        if (opt.proxy) forcedProxy = true;
        if (i !== cur) forcedProxy = !!opt.proxy;
        cur = i; hideError(); destroyHls(); setSpin(true);
        o.onSourceChange(i, l);
        const url = tc ? tcUrl(l) : srcUrl(l, opt.proxy);
        clearTimeout(loadWatch);
        // Watchdog: give up only when the source goes quiet. Every 'progress'/'loadedmetadata' event (bytes arriving)
        // re-arms the timer, so big files on slow links keep loading; total cap 3 minutes.
        const tStart = Date.now();
        const arm = () => {
          clearTimeout(loadWatch);
          loadWatch = setTimeout(() => {
            if (destroyed || cur !== i || video.readyState >= 3) return;
            try { video.removeEventListener('loadedmetadata', onMeta); } catch { }
            done(false);
            fail('This source is not responding (no video data for ' + Math.round((Date.now() - tStart) / 1000) + ' seconds)', l);
          }, tc ? 120000 : 30000);
        };
        const onProg = () => { if (cur === i && Date.now() - tStart < 180000) arm(); };
        if (video._csProg) { video.removeEventListener('progress', video._csProg); video.removeEventListener('loadedmetadata', video._csProg); }
        video._csProg = onProg;
        video.addEventListener('progress', onProg);
        video.addEventListener('loadedmetadata', onProg);
        arm();
        let settled = false;
        const done = (ok) => { if (!settled) { settled = true; resolve(ok); } };
        const onMeta = () => {
          video.removeEventListener('loadedmetadata', onMeta);
          if (resumeAt > 1) { try { video.currentTime = resumeAt; } catch { } }
          if (wasPlaying) safePlay(video);
          done(true);
        };
        video.addEventListener('loadedmetadata', onMeta);
        const bad = (m, extra) => { video.removeEventListener('loadedmetadata', onMeta); done(false); fail(m, l, extra, opt.silentFail); };
        video._csFail = (code, message) => {
          if (!tc && !opt.noCompat && l.type !== 'dash' && (code === 3 || code === 4) && !/^\d{3}\b/.test(String(message || ''))) {
            say('This video format isn’t supported by the browser — switching to compatibility mode');
            video.removeEventListener('loadedmetadata', onMeta); done(false); loadLink(i, { transcode: true, keepTime: opt.keepTime, startAt: opt.startAt || (video.currentTime || 0) }); return;
          }
          const why = ({ 1: 'aborted', 2: 'network error', 3: 'the video could not be decoded', 4: 'this format/source is not supported' })[code] || 'unknown error';
          bad('Playback failed: ' + why, { mediaErrorCode: code, mediaErrorMessage: message });
        };
        if (l.type === 'hls' || tc) {
          const startHls = () => {
            if (destroyed || cur !== i) return;
            if (window.Hls && Hls.isSupported()) {
              const h = new Hls({
                maxBufferLength: 60, maxMaxBufferLength: 120, backBufferLength: 40, maxBufferSize: 120 * 1000 * 1000, maxBufferHole: 0.5,
                enableWorker: true, lowLatencyMode: false, startFragPrefetch: true, capLevelToPlayerSize: true,
                // quicker start: no separate bandwidth test download, start at a quality that suits a home connection (the player adapts after the first segments)
                testBandwidth: false, abrEwmaDefaultEstimate: 6000000, abrBandWidthFactor: 0.92, abrBandWidthUpFactor: 0.7,
                fragLoadingMaxRetry: 5, manifestLoadingMaxRetry: 3, levelLoadingMaxRetry: 4, nudgeMaxRetry: 8, subtitleDisplay: false,
                fragLoadingTimeOut: tc ? 120000 : 45000, manifestLoadingTimeOut: tc ? 90000 : 30000, startPosition: resumeAt > 1 ? resumeAt : 0
              });
              hls = h; let netRetry = 0, mediaRetry = 0;
              h.on(Hls.Events.ERROR, (_e, data) => {
                if (!data.fatal) return;
                if (data.type === Hls.ErrorTypes.NETWORK_ERROR && ++netRetry < 4) { setTimeout(() => { try { h.startLoad(); } catch { } }, 400 * netRetry); return; }
                if (data.type === Hls.ErrorTypes.MEDIA_ERROR && ++mediaRetry < 4) { try { if (mediaRetry === 3) h.swapAudioCodec(); h.recoverMediaError(); } catch { } return; }
                try { h.destroy(); } catch { } if (hls === h) hls = null;
                bad('Playback failed (' + data.details + ')');
              });
              h.on(Hls.Events.MANIFEST_PARSED, () => {
                try { const cap = levelCapIndex(h.levels, maxQualityPref(store)); if (cap >= 0) h.autoLevelCapping = cap; } catch { }   // the highest quality chosen on this device
                if (wasPlaying) safePlay(video); if (panelKind === 'set') renderPanel();
              });
              h.on(Hls.Events.LEVEL_SWITCHED, () => { if (panelKind === 'set') renderPanel(); });
              h.on(Hls.Events.SUBTITLE_TRACKS_UPDATED, () => { if (panelKind === 'cc') renderPanel(); });
              h.on(Hls.Events.AUDIO_TRACKS_UPDATED, () => { if (panelKind === 'set') renderPanel(); });
              h.loadSource(url); h.attachMedia(video);
            } else if (video.canPlayType('application/vnd.apple.mpegurl')) { video.src = url; video.load(); }
            else bad('This browser can\'t play HLS streams');
          };
          if (window.Hls || !window.loadHls) startHls(); else window.loadHls().then(startHls);
        } else if (l.type === 'dash') { bad('DASH (.mpd) streams are not supported by this player'); }
        else { video.src = url; video.load(); safePlay(video); }
      });
    }

    // ---------- progress bar / time (rAF-driven so it glides instead of ticking 4x a second)
    function bufferedEnd() {
      const b = video.buffered, t = video.currentTime;
      for (let i = 0; i < b.length; i++) if (b.start(i) <= t + 0.5 && b.end(i) >= t) return b.end(i);
      return b.length ? b.end(b.length - 1) : 0;
    }
    function draw(now) {
      const dur = video.duration, t = dragging ? dragTime : (video.currentTime || 0);
      const frac = isFinite(dur) && dur > 0 ? clamp(t / dur, 0, 1) : 0;
      seekPlayed.style.transform = 'scaleX(' + frac + ')';
      seekThumb.style.left = (frac * 100) + '%';
      const el = fmt(t), rem = isFinite(dur) ? '\u2212' + fmt(Math.max(0, dur - t)) : '--:--', txt = el + '|' + rem;
      if (txt !== lastTimeText) { lastTimeText = txt; tElapsed.textContent = el; tRemain.textContent = rem; seek.setAttribute('aria-valuenow', String(Math.floor(t))); seek.setAttribute('aria-valuetext', fmt(t)); }
      if (!now || now - lastBufDraw > 400) {
        lastBufDraw = now || 0;
        seekBuf.style.transform = 'scaleX(' + (isFinite(dur) && dur > 0 ? clamp(bufferedEnd() / dur, 0, 1) : 0) + ')';
      }
      renderCaptions();
      const showSkip = !!o.onNext && isFinite(dur) && dur > 900 && t > 6 && t < 240 && !video.paused;   // episodes only: the first four minutes
      if (skipIntro.hidden === showSkip) skipIntro.hidden = !showSkip;
      if (o.onNext && isFinite(dur) && dur > 120 && dur - t < 25 && !video.ended && !upNext.classList.contains('dismissed') && !upNext.classList.contains('on')) showUpNext(false);
    }
    function loop(now) { draw(now); raf = requestAnimationFrame(loop); }
    function startLoop() { if (!raf) raf = requestAnimationFrame(loop); }
    function stopLoop() { if (raf) { cancelAnimationFrame(raf); raf = 0; } draw(); }
    function pctOf(ev) { const r = seek.getBoundingClientRect(); return clamp((ev.clientX - r.left) / Math.max(1, r.width), 0, 1); }
    function tip(ev) {
      const f = pctOf(ev), dur = video.duration;
      seekTip.textContent = fmt(isFinite(dur) ? f * dur : 0);
      const w = seek.clientWidth, tw = seekTip.offsetWidth || 50;
      seekTip.style.left = clamp(f * w, tw / 2, w - tw / 2) + 'px';
    }
    on(seek, 'pointermove', (ev) => { tip(ev); if (dragging) { dragTime = pctOf(ev) * (video.duration || 0); draw(); } });
    on(seek, 'pointerdown', (ev) => {
      if (!isFinite(video.duration)) return;
      dragging = true; dragTime = pctOf(ev) * video.duration; seek.classList.add('drag');
      try { seek.setPointerCapture(ev.pointerId); } catch { } tip(ev); draw(); ev.preventDefault();
    });
    const endDrag = (ev) => {
      if (!dragging) return; dragging = false; seek.classList.remove('drag');
      seekTo(pctOf(ev) * (video.duration || 0)); draw();
    };
    on(seek, 'pointerup', endDrag); on(seek, 'pointercancel', () => { dragging = false; seek.classList.remove('drag'); });
    on(seek, 'keydown', (ev) => { if (ev.key === 'ArrowLeft') { skip(-5); ev.preventDefault(); ev.stopPropagation(); } else if (ev.key === 'ArrowRight') { skip(5); ev.preventDefault(); ev.stopPropagation(); } });

    // ---------- controls visibility
    function showControls() {
      root.classList.remove('cs-idle'); clearTimeout(idleTimer);
      if (paused() || panelKind || dragging) return;
      idleTimer = setTimeout(() => { if (!paused() && !panelKind && !dragging && !bottom.matches(':hover') && !top.matches(':hover')) root.classList.add('cs-idle'); else showControls(); }, 3000);
    }
    on(root, 'pointermove', (ev) => { if (ev.pointerType !== 'touch') showControls(); });
    on(root, 'pointerleave', () => { if (!paused() && !panelKind) { clearTimeout(idleTimer); idleTimer = setTimeout(() => root.classList.add('cs-idle'), 600); } });
    on(root, 'keydown', showControls);
    function setSpin(v) { clearTimeout(spinTimer); if (!v) { spinner.classList.remove('on'); root.classList.remove('cs-spin'); return; } spinTimer = setTimeout(() => { spinner.classList.add('on'); root.classList.add('cs-spin'); }, 250); }

    // ---------- gestures on the picture
    let clickTimer = 0, lastTap = { t: 0, x: 0 };
    function surfaceTarget(ev) { return ev.target === video || ev.target === root || ev.target === ccBox || ev.target === flash || ev.target === bBig || ev.target.closest('.cs-big'); }
    on(root, 'pointerup', (ev) => {
      if (!surfaceTarget(ev)) return;
      if (ev.button !== undefined && ev.button > 0) return;
      if (panelKind) { closePanel(); return; }
      if (Date.now() - closedAt < 400) return;   // the click that just closed a menu must not also pause the video
      if (ev.pointerType === 'touch' || ev.pointerType === 'pen') {
        const now = Date.now(), r = root.getBoundingClientRect(), x = (ev.clientX - r.left) / r.width;
        if (now - lastTap.t < 320 && Math.abs(x - lastTap.x) < 0.25) {
          lastTap.t = 0; clearTimeout(clickTimer);
          if (x < 0.4) skip(-10, 'left'); else if (x > 0.6) skip(10, 'right'); else toggleFs();
          return;
        }
        lastTap = { t: now, x };
        clickTimer = setTimeout(() => { if (root.classList.contains('cs-idle') || ev.target.closest('.cs-big')) { showControls(); if (ev.target.closest('.cs-big')) toggle(true); } else if (paused()) toggle(true); else root.classList.add('cs-idle'); }, 330);
        return;
      }
      clearTimeout(clickTimer);
      clickTimer = setTimeout(() => toggle(), 220);   // wait: a double-click means fullscreen, not pause
    });
    on(root, 'dblclick', (ev) => { if (!surfaceTarget(ev) || ev.pointerType === 'touch') return; clearTimeout(clickTimer); toggleFs(); });
    on(root, 'wheel', (ev) => {
      if (!(ev.target === video || ev.target === root || ev.target.closest('.cs-volwrap'))) return;
      if (!root.classList.contains('cs-fs') && !ev.target.closest('.cs-volwrap')) return;
      ev.preventDefault(); setVolume(volume + (ev.deltaY < 0 ? 0.05 : -0.05));
    }, { passive: false });

    // ---------- keyboard
    on(document, 'keydown', (ev) => {
      if (destroyed || ev.ctrlKey || ev.metaKey || ev.altKey) return;
      const t = ev.target; if (t && (/^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName) && t !== vol || t.isContentEditable)) return;
      const k = ev.key; let handled = true;
      if (k === ' ' || k === 'k' || k === 'K') { if (t && t.tagName === 'BUTTON' && k === ' ') return; toggle(); }
      else if (k === 'ArrowLeft') skip(-10); else if (k === 'ArrowRight') skip(10);
      else if (k === 'j' || k === 'J') skip(-10); else if (k === 'l' || k === 'L') skip(10);
      else if (k === 'ArrowUp') setVolume(volume + 0.05); else if (k === 'ArrowDown') setVolume(volume - 0.05);
      else if (k === 'm' || k === 'M') toggleMute();
      else if (k === 'f' || k === 'F') toggleFs();
      else if (k === 'c' || k === 'C') quickToggleCaptions();
      else if (k === 'n' || k === 'N') { if (o.onNext) o.onNext(); else handled = false; }
      else if (k === 'Escape') { if (!helpBox.hidden) helpBox.hidden = true; else if (panelKind) closePanel(); else handled = false; }
      else if (k === '?' || k === 'h' || k === 'H') toggleHelp();
      else if (k === 's' || k === 'S') { if (!skipIntro.hidden) skipIntro.click(); else skip(85); }
      else if (k === '>' ) setSpeed(nextSpeed(1)); else if (k === '<') setSpeed(nextSpeed(-1));
      else if (k === 'z' || k === 'Z') { adjustOffset(-0.1); } else if (k === 'x' || k === 'X') { adjustOffset(0.1); }
      else if (k === 'Home') seekTo(0); else if (k === 'End') seekTo((video.duration || 0) - 1);
      else if (/^[0-9]$/.test(k)) seekTo((video.duration || 0) * Number(k) / 10);
      else if ((k === ',' || k === '.') && video.paused) { try { video.currentTime += k === ',' ? -1 / 30 : 1 / 30; } catch { } }
      else handled = false;
      if (handled) { ev.preventDefault(); showControls(); }
    });
    const SPEEDS = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
    function toggleHelp() {
      if (helpBox.hidden) {
        const rows = [['Space / K', 'Play / pause'], ['\u2190 \u2192 / J L', 'Back / forward 10 s'], ['\u2191 \u2193 or wheel', 'Volume (up to 300%)'], ['M', 'Mute'], ['F or double-click', 'Fullscreen'], ['C', 'Subtitles on / off'],
          ['Z / X', 'Subtitles earlier / later'], ['< >', 'Slower / faster'], ['0 \u2013 9', 'Jump to 0\u201390 %'], ['S', 'Skip 85 s (intro)'], ['N', 'Next episode'], [', .', 'Frame by frame (paused)'], ['?', 'This help']];
        helpBox.replaceChildren(mk('div', 'cs-help-t', null, 'Keyboard shortcuts'), ...rows.map(([k, d]) => mk('div', 'cs-help-r', null, mk('kbd', '', null, k), mk('span', '', null, d))));
      }
      helpBox.hidden = !helpBox.hidden;
    }
    function nextSpeed(d) { const i = SPEEDS.findIndex((s) => Math.abs(s - video.playbackRate) < 0.01); return SPEEDS[clamp((i < 0 ? 2 : i) + d, 0, SPEEDS.length - 1)]; }

    // ---------- captions: rendering
    function fitCaptions() {
      const h = root.clientHeight || 400;
      ccBox.style.fontSize = Math.max(14, h * 0.045 * subStyle.size) + 'px';
    }
    function applyCaptionStyle() {
      ccBox.dataset.bg = subStyle.bg; ccBox.style.color = subStyle.color; fitCaptions();
      store.set('cs.sub.style', subStyle);
    }
    function activeCues(t) {
      if (!track) return [];
      if (track.native) {
        try { return Array.from(track.native.activeCues || []).map((c) => ({ s: c.startTime, e: c.endTime, t: c.text || '' })); } catch { return []; }
      }
      const c = track.cues, tt = t - subOffset; if (!c.length) return [];
      if (cueIdx >= c.length || c[cueIdx].s > tt) cueIdx = 0;
      // walk forward from the last known position (cheap in the normal case), binary-search after a seek backwards
      if (cueIdx > 0 && c[cueIdx - 1].e > tt) {
        let lo = 0, hi = c.length - 1;
        while (lo < hi) { const mid = (lo + hi) >> 1; if (c[mid].e <= tt) lo = mid + 1; else hi = mid; }
        cueIdx = lo;
      }
      while (cueIdx < c.length - 1 && c[cueIdx].e <= tt) cueIdx++;
      const out = [];
      for (let i = Math.max(0, cueIdx - 3); i < Math.min(c.length, cueIdx + 6); i++) if (c[i].s <= tt && tt < c[i].e) out.push(c[i]);
      return out;
    }
    function renderCaptions() {
      if (!track) { if (lastActiveKey) { ccBox.replaceChildren(); lastActiveKey = ''; } return; }
      const act = activeCues(video.currentTime || 0);
      const key = act.map((c) => c.s + '|' + c.t).join('§');
      if (key === lastActiveKey) return;
      lastActiveKey = key;
      ccBox.replaceChildren(...act.map((c) => cueNode(c.t)));
    }
    function setTrack(tr, label) {
      track = tr; lastActiveKey = ''; cueIdx = 0; ccBox.replaceChildren();
      if (tr && !tr.native) tr.label = label || tr.label;
      bCC.classList.toggle('active', !!tr);
      if (panelKind) renderPanel();
      draw();
    }
    function adjustOffset(d) {
      subOffset = Math.round((subOffset + d) * 10) / 10; lastActiveKey = ''; renderCaptions();
      say('Subtitle delay ' + (subOffset > 0 ? '+' : '') + subOffset.toFixed(1) + 's'); if (panelKind === 'cc') renderPanel();
    }
    function offTrack() {
      if (track && track.native) { try { track.native.mode = 'disabled'; } catch { } }
      if (hls && hls.subtitleTracks && hls.subtitleTracks.length) { try { hls.subtitleTrack = -1; } catch { } }
      setTrack(null); store.set('cs.sub.lang', 'off'); say('Subtitles off');
    }
    let lastLangKey = '';
    function quickToggleCaptions() {
      if (track) { lastLangKey = track.lang || lastLangKey; offTrack(); return; }
      const want = lastLangKey || store.get('cs.sub.lang', '') || 'en';
      selectLanguage(want === 'off' ? 'en' : want);
    }

    // ---------- captions: loading
    function adoptText(text, lang, label, extra) {
      const cues = parseCues(text);
      if (!cues.length) throw new Error('This subtitle file has no readable lines');
      subOffset = 0;
      setTrack(Object.assign({ cues, lang: langKey(lang) || lang || '', label }, extra || {}), label);
      say('Subtitles: ' + label);
    }
    async function loadRemote(path, lang, label) {
      if (!o.getText) throw new Error('Subtitles are unavailable');
      const text = await o.getText(path);
      adoptText(text, lang, label);
      const k = langKey(lang); if (k) { store.set('cs.sub.lang', k); lastLangKey = k; }
    }
    function fileUrl(r) { return '/api/subtitles/file?' + new URLSearchParams({ url: r.url, enc: r.enc || '', lang: r.lang || '' }).toString(); }
    async function searchOnline(force) {
      const m = o.meta || {};
      const q = (onlineQuery || m.query || '').trim();
      if (!q || !o.getJson) { online = { results: [], q }; return online; }
      if (online && online.q === q && !force) return online;
      onlineBusy = true; onlineErr = ''; if (panelKind === 'cc') renderPanel();
      try {
        const p = new URLSearchParams({ q, langs: 'en,ar' });
        if (m.year) p.set('year', m.year); if (m.season) p.set('season', m.season); if (m.episode) p.set('episode', m.episode);
        const r = await o.getJson('/api/subtitles/search?' + p.toString());
        online = { q, results: r.results || [] };
      } catch (e) { online = { q, results: [] }; onlineErr = e.message || 'Search failed'; }
      onlineBusy = false; if (panelKind === 'cc') renderPanel();
      return online;
    }
    async function useOnline(r) {
      say('Loading ' + (r.lang === 'ar' ? 'Arabic' : 'English') + ' subtitles…');
      try { await loadRemote(fileUrl(r), r.lang, langName(r.lang) + ' · ' + shortLabel(r.label)); }
      catch (e) { say('Could not load subtitles'); onlineErr = e.message || 'Download failed'; if (panelKind === 'cc') renderPanel(); }
    }
    const shortLabel = (s) => String(s || '').replace(/\.(srt|vtt)$/i, '').slice(0, 48);
    /** English / Arabic quick pick: use the source's own caption if it has one, else the best online match. */
    async function selectLanguage(k, quiet) {
      const own = subsFromSource.find((s) => langKey(s.lang) === k);
      if (own) { try { await loadRemote('/api/subtitles/file?' + new URLSearchParams({ url: own.url, lang: k }).toString(), k, langName(k) + ' (from source)'); return true; } catch { /* fall through to online */ } }
      const st = await searchOnline();
      const best = (st.results || []).find((r) => r.lang === k);
      if (!best) { if (!quiet) say('No ' + (k === 'ar' ? 'Arabic' : 'English') + ' subtitles found — try the search box in the CC menu'); store.set('cs.sub.lang', k); return false; }
      await useOnline(best); return !!track;
    }
    async function pickLocalFile() {
      const inp = mk('input', null, { type: 'file', accept: '.srt,.vtt,.txt,text/vtt' }); inp.style.display = 'none';
      inp.addEventListener('change', async () => {
        const f = inp.files && inp.files[0]; if (!f) return;
        try {
          const buf = await f.arrayBuffer();
          const ar = /(^|[._\-\s])(ar|ara|arabic)([._\-\s]|$)/i.test(f.name) || langKey(store.get('cs.sub.lang', '')) === 'ar';
          adoptText(decodeBytes(buf, ar), '', f.name.replace(/\.[^.]+$/, '').slice(0, 40));
        } catch (e) { say(e.message || 'Could not read that file'); }
        inp.remove();
      });
      document.body.append(inp); inp.click();
    }
    function nativeTracks() {
      const out = [];
      try { for (const t of Array.from(video.textTracks || [])) if ((t.kind === 'subtitles' || t.kind === 'captions') && t.label !== 'cspc') out.push(t); } catch { }
      return out;
    }
    function useNative(t) {
      try {
        if (hls && hls.subtitleTracks && hls.subtitleTracks.length) { const idx = hls.subtitleTracks.findIndex((x) => x.name === t.label); if (idx >= 0) hls.subtitleTrack = idx; }
        t.mode = 'hidden'; subOffset = 0;
        setTrack({ native: t, lang: langKey(t.language || t.label), label: t.label || t.language || 'Stream track' }, t.label);
        say('Subtitles: ' + (t.label || t.language || 'stream track'));
      } catch { say('Could not use that subtitle track'); }
    }

    // ---------- panels (captions + settings)
    let closedAt = 0;
    let healthRows = null, healthErr = '', healthBusy = false, showAllHealth = false, healthTimer = 0;
    let lanBase = '', pinOn = false, castBusy = false, castActive = false, castName = '', castState = '', castErr = false, castListening = false;
    function closePanel() { closedAt = Date.now(); clearInterval(healthTimer); panelKind = ''; panel.hidden = true; panel.replaceChildren(); bCC.classList.remove('open'); bSet.classList.remove('open'); bSrc.classList.remove('open'); root.classList.remove('cs-srcopen'); if (bSrv) bSrv.classList.remove('open'); showControls(); }
    function togglePanel(kind) {
      if (panelKind === kind) { closePanel(); return; }
      panelKind = kind; panel.hidden = false; renderPanel(); showControls();
      bCC.classList.toggle('open', kind === 'cc'); bSet.classList.toggle('open', kind === 'set'); bSrc.classList.toggle('open', kind === 'src'); root.classList.toggle('cs-srcopen', kind === 'src'); if (bSrv) bSrv.classList.toggle('open', kind === 'srv');
      if (kind === 'cc' && !online && !onlineBusy) searchOnline();
      if (kind === 'src') { loadStatus(); loadHealth(); clearInterval(healthTimer); healthTimer = setInterval(() => { if (panelKind === 'src') loadHealth(); }, 15000); }
    }
    on(document, 'pointerdown', (ev) => { if (panelKind && !panel.contains(ev.target) && !bCC.contains(ev.target) && !bSet.contains(ev.target) && !bSrc.contains(ev.target) && !(bSrv && bSrv.contains(ev.target)) && root.contains(ev.target)) { ev.stopPropagation(); closePanel(); } }, true);
    const row = (label, selected, fn, right) => mk('button', 'cs-row' + (selected ? ' sel' : ''), { type: 'button', onclick: fn, role: 'menuitemradio', 'aria-checked': selected ? 'true' : 'false' },
      mk('span', 'cs-tick', null, selected ? icon('check') : null), mk('span', 'cs-rowl', { dir: 'auto' }, label), right ? mk('span', 'cs-rowr', null, right) : null);
    const head = (t) => mk('div', 'cs-head', null, t);
    function seg(opts, cur, fn) { return mk('div', 'cs-seg', null, opts.map(([lab, val]) => mk('button', 'cs-segb' + (val === cur ? ' on' : ''), { type: 'button', onclick: () => fn(val) }, lab))); }

    function renderPanel() {
      if (!panelKind) return;
      const keepScroll = panel.scrollTop;
      panel.replaceChildren(panelKind === 'cc' ? ccPanel() : panelKind === 'srv' ? srvPanel() : panelKind === 'src' ? srcPanel() : setPanel());
      panel.scrollTop = keepScroll;
    }
    function ccPanel() {
      const box = mk('div', 'cs-pbox');
      const curLang = track ? (track.lang || '') : '';
      box.append(head('Subtitles'));
      box.append(row('Off', !track, () => { offTrack(); }));
      const quick = (k) => {
        const isSel = !!track && curLang === k;
        const n = online && online.results ? online.results.filter((r) => r.lang === k).length : 0;
        const own = subsFromSource.some((s) => langKey(s.lang) === k);
        const right = isSel ? '' : (onlineBusy && !own ? '…' : (own ? 'in source' : (online ? (n ? n + ' found' : 'none') : '')));
        return row(LANGS[k], isSel, () => selectLanguage(k), right);
      };
      box.append(quick('en'), quick('ar'));
      const others = subsFromSource.filter((s) => !langKey(s.lang));
      const ownLang = subsFromSource.filter((s) => langKey(s.lang));
      if (others.length || ownLang.length > 2) {
        box.append(head('From this source'));
        for (const s of subsFromSource) {
          const lab = langName(s.lang) + (langKey(s.lang) ? '' : '');
          box.append(row(lab, !!track && track.label === lab + ' (from source)', () => loadRemote('/api/subtitles/file?' + new URLSearchParams({ url: s.url, lang: langKey(s.lang) }).toString(), s.lang, lab + ' (from source)').catch((e) => say(e.message || 'Could not load')), 'source'));
        }
      }
      const nt = nativeTracks();
      if (nt.length) {
        box.append(head('Embedded in the stream'));
        for (const t of nt) box.append(row(t.label || t.language || 'Track', !!track && track.native === t, () => useNative(t)));
      }
      // online search
      box.append(head('Find subtitles online'));
      const qIn = mk('input', 'cs-input', { type: 'search', placeholder: 'Movie or show title (English)', value: onlineQuery || (o.meta && o.meta.query) || '', dir: 'auto', 'aria-label': 'Subtitle search title' });
      const go = () => { onlineQuery = qIn.value.trim(); expandOnline = true; searchOnline(true); };
      qIn.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); go(); } e.stopPropagation(); });
      qIn.addEventListener('keyup', (e) => e.stopPropagation());
      box.append(mk('div', 'cs-search', null, qIn, mk('button', 'cs-pill', { type: 'button', onclick: go }, 'Search')));
      if (onlineBusy) box.append(mk('div', 'cs-note', null, 'Searching OpenSubtitles…'));
      else if (onlineErr) box.append(mk('div', 'cs-note err', null, onlineErr));
      else if (online && !online.results.length) box.append(mk('div', 'cs-note', null, 'No subtitles found for “' + online.q + '”. Subtitle names are usually English, so try the original title.'));
      if (online && online.results.length) {
        const list = online.results;
        const shown = expandOnline ? list : list.slice(0, 0);
        box.append(mk('button', 'cs-row more', { type: 'button', onclick: () => { expandOnline = !expandOnline; renderPanel(); } },
          mk('span', 'cs-tick'), mk('span', 'cs-rowl', null, (expandOnline ? 'Hide' : 'Show') + ' all ' + list.length + ' results')));
        for (const r of shown) {
          box.append(row((r.lang === 'ar' ? 'AR · ' : 'EN · ') + shortLabel(r.label), !!track && track.label && track.label.endsWith(shortLabel(r.label)) && track.lang === r.lang,
            () => useOnline(r), (r.hi ? 'SDH · ' : '') + '⬇ ' + r.downloads));
        }
      }
      box.append(mk('button', 'cs-row', { type: 'button', onclick: pickLocalFile }, mk('span', 'cs-tick'), mk('span', 'cs-rowl', null, 'Load a file from this device… (.srt / .vtt)')));
      // appearance + sync
      box.append(head('Appearance'));
      box.append(mk('div', 'cs-opt', null, mk('span', null, 'Size'), seg([['S', 0.7], ['M', 1], ['L', 1.4], ['XL', 1.9]], subStyle.size, (v) => { subStyle.size = v; applyCaptionStyle(); renderPanel(); })));
      box.append(mk('div', 'cs-opt', null, mk('span', null, 'Style'), seg([['Outline', 'outline'], ['Box', 'box'], ['Plain', 'none']], subStyle.bg, (v) => { subStyle.bg = v; applyCaptionStyle(); renderPanel(); })));
      box.append(mk('div', 'cs-opt', null, mk('span', null, 'Color'), seg([['White', '#ffffff'], ['Yellow', '#ffe14d'], ['Cyan', '#7ff0ff']], subStyle.color, (v) => { subStyle.color = v; applyCaptionStyle(); renderPanel(); })));
      box.append(mk('div', 'cs-opt', null, mk('span', null, 'Delay'), mk('div', 'cs-seg', null,
        mk('button', 'cs-segb', { type: 'button', onclick: () => adjustOffset(-0.5) }, '−0.5s'),
        mk('button', 'cs-segb on', { type: 'button', onclick: () => { subOffset = 0; lastActiveKey = ''; renderPanel(); } }, (subOffset > 0 ? '+' : '') + subOffset.toFixed(1) + 's'),
        mk('button', 'cs-segb', { type: 'button', onclick: () => adjustOffset(0.5) }, '+0.5s'))));
      box.append(mk('div', 'cs-note', null, 'Shortcuts: C on/off · Z / X delay −/+ 0.1s'));
      return box;
    }
    function srvPanel() {
      const box = mk('div', 'cs-pbox');
      box.append(head('Servers'));
      const cats = [
        { id: 'lib', label: 'My Library', sub: 'Your files' },
        { id: 'direct', label: '⚡ Fast Direct', sub: 'Native HLS Players' },
        { id: 'embed', label: '🌐 Third-Party Web Mirrors', sub: 'Backup Web Embeds' },
        { id: 'ext', label: 'Extension Sources', sub: 'CloudStream extensions' },
        { id: 'addon', label: 'Stremio Addons', sub: 'Addon streams' }
      ];
      const catId = (sv) => sv.cat || (sv.kind === 'lib' ? 'lib' : sv.kind === 'ext' ? 'ext' : sv.kind === 'addon' ? 'addon' : (sv.id === 'embed:auto' || sv.id === 'embed:buzz') ? 'direct' : 'embed');
      for (const cat of cats) {
        const items = (o.servers || []).filter(sv => catId(sv) === cat.id);
        if (!items.length) continue;
        box.append(head(cat.label + ' — ' + cat.sub));
        for (const sv of items) box.append(row(sv.label, sv.id === o.serverId, () => { closePanel(); if (sv.id !== o.serverId) o.onServer(sv.id); }, sv.sub || ''));
      }
      box.append(mk('div', 'cs-note', null, 'Every server that has this title. If one does not play, pick another - your place is kept.'));
      return box;
    }
    // ---------- Sources: this title's links, scraper health on this PC, and play elsewhere (Chromecast, external player)
    const SRC_RANK = { failing: 0, slow: 1, ok: 2, paused: 3, idle: 4 };
    const SRC_LABEL = { ok: 'Working', slow: 'Slow', failing: 'Failing', paused: 'Paused', idle: 'Not used yet' };
    function agoText(ts) {
      if (!ts) return 'never';
      const s = Math.max(0, Math.round((Date.now() - ts) / 1000));
      if (s < 60) return s + ' s ago';
      if (s < 3600) return Math.round(s / 60) + ' min ago';
      if (s < 86400) return Math.round(s / 3600) + ' h ago';
      return Math.round(s / 86400) + ' d ago';
    }
    function loadHealth() {
      if (!o.getJson || healthBusy) return;
      healthBusy = true; healthErr = '';
      Promise.resolve().then(() => o.getJson('/api/health'))
        .then((r) => { healthRows = (r && r.sources) || []; })
        .catch((e) => { healthErr = 'Could not load scraper health: ' + ((e && e.message) || 'unknown error'); })
        .finally(() => { healthBusy = false; if (panelKind === 'src') renderPanel(); });
    }
    function loadStatus() {
      if (!o.getJson) return;
      Promise.resolve().then(() => o.getJson('/api/status')).then((s) => {
        lanBase = (s && s.lanUrl) || ''; pinOn = !!(s && s.pinRequired);
        if (panelKind === 'src') renderPanel();
      }).catch(() => { });
    }
    /** An address another device can open: always the PC's LAN address, never this page's own origin (localhost means nothing to a TV). */
    function lanAbs(path) {
      if (!path || !lanBase) return '';
      if (/^https?:\/\//i.test(path)) return path;
      return lanBase + (path.charAt(0) === '/' ? '' : '/') + path;
    }
    /** The address of the link being played now (its converted copy when Compatibility mode is on). */
    function currentStreamPath() {
      const l = links[cur];
      if (!l) return '';
      return curTc ? tcUrl(l) : srcUrl(l, true);
    }
    /** MIME type for the receiver: HLS and dash are adaptive, the rest are plain files. */
    function castType(l, path) {
      if (curTc || (l && l.type === 'hls') || /\.m3u8(\W|$)/i.test(path)) return 'application/x-mpegurl';
      if ((l && l.type === 'dash') || /\.mpd(\W|$)/i.test(path)) return 'application/dash+xml';
      if (/\.webm(\W|$)/i.test(path)) return 'video/webm';
      return 'video/mp4';
    }
    function healthRow(r) {
      const calls = r.calls || 0;
      const avg = (r.avgMs || 0) >= 1000 ? ((r.avgMs / 1000).toFixed(1) + ' s') : ((r.avgMs || 0) + ' ms');
      let sub = calls ? (calls + ' call' + (calls === 1 ? '' : 's') + ' · ' + (r.fail || 0) + ' failed · avg ' + avg + ' · last ok ' + agoText(r.lastOkAt)) : 'Not used since the app started';
      if (r.status === 'paused') sub = 'Timed out recently, skipped for a few minutes · ' + sub;
      return mk('div', 'cs-hrow', null,
        mk('div', 'cs-htop', null, mk('span', 'cs-hname', { title: r.name }, r.name), mk('span', 'cs-hbadge st-' + r.status, null, SRC_LABEL[r.status] || r.status)),
        mk('div', 'cs-hsub', null, sub),
        r.status === 'failing' && r.lastError ? mk('div', 'cs-herr', { title: r.lastError }, 'Last error ' + agoText(r.lastErrAt) + ': ' + r.lastError) : null);
    }
    function healthBlock(box) {
      box.append(head('Scraper health on this PC'));
      if (healthErr) box.append(mk('div', 'cs-note err', null, healthErr));
      if (!healthRows) { if (!healthErr) box.append(mk('div', 'cs-note', null, 'Checking the scrapers…')); return; }
      const rows = healthRows.slice().sort((a, b) => (SRC_RANK[a.status] - SRC_RANK[b.status]) || String(a.name).localeCompare(String(b.name)));
      const n = (s) => rows.filter((r) => r.status === s).length;
      box.append(mk('div', 'cs-note', null, n('ok') + ' working · ' + n('slow') + ' slow · ' + n('failing') + ' failing · ' + n('paused') + ' paused · ' + n('idle') + ' not used yet. Counted since the PC app started.'));
      const used = rows.filter((r) => r.status !== 'idle');
      const shown = showAllHealth ? rows : used;
      if (!shown.length) box.append(mk('div', 'cs-note', null, 'No scraper has been called since the app started. Search or open a title to check them.'));
      for (const r of shown) box.append(healthRow(r));
      const hidden = rows.length - used.length;
      if (hidden > 0) box.append(mk('button', 'cs-row more', { type: 'button', onclick: () => { showAllHealth = !showAllHealth; renderPanel(); } }, showAllHealth ? 'Hide the ' + hidden + ' not used yet' : 'Show the ' + hidden + ' not used yet'));
      box.append(mk('button', 'cs-row more', { type: 'button', onclick: () => loadHealth() }, 'Refresh health'));
    }
    const act = (label, sub, fn, dis) => mk('button', 'cs-row', { type: 'button', onclick: fn, disabled: dis }, mk('span', 'cs-rowl', null, label), sub ? mk('span', 'cs-rowr', null, sub) : null);

    /** Chromecast sender: Google's Cast framework, loaded on first use. Works in Chrome and Edge. */
    let castReady = null;
    function loadCastSdk() {
      if (castReady) return castReady;
      castReady = new Promise((resolve, reject) => {
        if (window.cast && cast.framework) return resolve();
        window.__onGCastApiAvailable = (ok) => (ok ? resolve() : reject(new Error('Chromecast is not available in this browser')));
        const s = document.createElement('script');
        s.src = 'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1';
        s.onerror = () => reject(new Error('the Chromecast library could not be loaded (no internet, or the browser blocks it)'));
        document.head.append(s);
      });
      castReady.catch(() => { castReady = null; });
      return castReady;
    }
    async function castNow() {
      if (castBusy || castActive) return;
      if (!/Chrome\/|Edg\//.test(navigator.userAgent)) { castErr = true; castState = 'Chromecast needs Chrome or Edge. Use "Open in VLC or another player" instead.'; renderPanel(); return; }
      const l = links[cur], path = currentStreamPath(), abs = lanAbs(path);
      if (!abs) { castErr = true; castState = 'Start a source first, then cast it.'; renderPanel(); return; }
      castBusy = true; castErr = false; castState = 'Choose your Chromecast…'; renderPanel();
      try {
        await loadCastSdk();
        const ctx = cast.framework.CastContext.getInstance();
        ctx.setOptions({ receiverApplicationId: chrome.cast.media.DEFAULT_MEDIA_RECEIVER_APP_ID, autoJoinPolicy: chrome.cast.AutoJoinPolicy.ORIGIN_SCOPED });
        if (!castListening) {
          castListening = true;
          ctx.addEventListener(cast.framework.CastContextEventType.SESSION_STATE_CHANGED, (e) => {
            if (e.sessionState === cast.framework.SessionState.SESSION_ENDED) { castActive = false; castName = ''; castErr = false; castState = 'The Chromecast disconnected.'; if (panelKind === 'src') renderPanel(); }
          });
        }
        let session = ctx.getCurrentSession();
        if (!session) { await ctx.requestSession(); session = ctx.getCurrentSession(); }
        if (!session) throw new Error('no Chromecast was chosen');
        const mi = new chrome.cast.media.MediaInfo(abs, castType(l, path));
        mi.streamType = chrome.cast.media.StreamType.BUFFERED;
        const md = new chrome.cast.media.GenericMediaMetadata(); md.title = o.title || 'REFA3Y'; mi.metadata = md;
        const poster = lanAbs(o.poster); if (poster) md.images = [new chrome.cast.Image(poster)];
        const req = new chrome.cast.media.LoadRequest(mi); req.autoplay = true; req.currentTime = video.currentTime || 0;
        castState = 'Starting on the Chromecast…'; renderPanel();
        await session.loadMedia(req);
        const dev = session.getCastDevice ? session.getCastDevice() : null;
        castActive = true; castName = (dev && dev.friendlyName) || 'Chromecast';
        castState = 'Playing on ' + castName + '. This screen is paused.';
        try { video.pause(); } catch { }
      } catch (e) {
        castErr = true;
        castState = e && e.code === 'cancel' ? 'Cast cancelled.' : 'Cast failed: ' + ((e && (e.description || e.message)) || 'unknown error') + '. Check that the Chromecast is on the same Wi-Fi as this PC.';
      } finally { castBusy = false; if (panelKind === 'src') renderPanel(); }
    }
    async function stopCast() {
      try { const s = cast.framework.CastContext.getInstance().getCurrentSession(); if (s) await s.endSession(true); } catch { }
      castActive = false; castName = ''; castErr = false; castState = 'Stopped casting. Press play here to continue.';
      if (panelKind === 'src') renderPanel();
    }
    /** Playlist file for VLC, mpv, PotPlayer and similar: opens the stream in the player you already use. */
    function openM3u() {
      const abs = lanAbs(currentStreamPath());
      if (!abs) return say('Start a source first');
      const title = (o.title || 'REFA3Y').replace(/[\r\n]+/g, ' ');
      const name = title.replace(/[^\w .-]+/g, '').trim().slice(0, 60) || 'stream';
      const blob = new Blob(['#EXTM3U\n#EXTINF:-1,' + title + '\n' + abs + '\n'], { type: 'audio/x-mpegurl' });
      const a = mk('a', null, { href: URL.createObjectURL(blob), download: name + '.m3u' });
      document.body.append(a); a.click();
      setTimeout(() => { try { URL.revokeObjectURL(a.href); } catch { } a.remove(); }, 4000);
      say('Playlist saved. Open it in VLC, mpv or PotPlayer.');
    }
    function copyLink() {
      const abs = lanAbs(currentStreamPath());
      if (!abs) return say('Start a source first');
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(abs).then(() => say('Stream link copied'), () => say('Could not copy. Link: ' + abs));
      else say('Copy this link: ' + abs);
    }
    /** Android: hand the stream to VLC for Android (opens only when VLC is installed). */
    function androidIntent(abs) {
      const m = abs.match(/^(https?):\/\/(.+)$/i);
      return m ? 'intent://' + m[2] + '#Intent;scheme=' + m[1].toLowerCase() + ';action=android.intent.action.VIEW;type=video/*;package=org.videolan.vlc;end' : '';
    }
    function playBlock(box) {
      box.append(head('Play elsewhere'));
      if (pinOn) { box.append(mk('div', 'cs-note err', null, 'Cast and external-player links are off while the PC has a PIN lock, because the link would have to carry the PIN. Remove the PIN in Settings on the PC to use them.')); return; }
      if (!lanBase) { box.append(mk('div', 'cs-note', null, 'Looking up the PC address…')); return; }
      const path = currentStreamPath(), abs = lanAbs(path);
      if (!abs) { box.append(mk('div', 'cs-note', null, 'Start a source first, then you can send it to another screen.')); return; }
      const castWarn = !curTc && /\.mkv(\W|$)/i.test(path) ? 'This file is MKV, which a Chromecast does not play. Turn on Compatibility mode (Settings) first, then cast.' : '';
      box.append(act(castActive ? 'Stop casting' : 'Cast to Chromecast', castBusy ? 'Connecting…' : (castActive ? castName : ''), castActive ? stopCast : castNow, castBusy));
      if (castState) box.append(mk('div', 'cs-note' + (castErr ? ' err' : ''), null, castState));
      if (castWarn) box.append(mk('div', 'cs-note err', null, castWarn));
      box.append(act('Open in VLC or another player', 'downloads .m3u', openM3u));
      box.append(act('Copy stream link', '', copyLink));
      const intent = androidIntent(abs);
      if (intent && /Android/i.test(navigator.userAgent)) box.append(mk('a', 'cs-row', { href: intent }, mk('span', 'cs-rowl', null, 'Open in VLC for Android')));
      box.append(mk('div', 'cs-note', null, 'These links work for any device on the same network as this PC, while the PC app is running.'));
    }
    function srcPanel() {
      const box = mk('div', 'cs-pbox cs-srcbox');
      box.append(head('Sources for this title'));
      if (links.length) links.forEach((l, i) => box.append(row(l.quality || l.name || ('Source ' + (i + 1)), i === cur, () => { triedSources.clear(); loadLink(i, { keepTime: true }); renderPanel(); }, l.name && l.quality ? l.name : '')));
      else box.append(mk('div', 'cs-note', null, 'No playable links yet.'));
      healthBlock(box);
      playBlock(box);
      return box;
    }

    /** Highest quality for this device. Applies at once to an adaptive (HLS) stream; for a plain file, to the next video opened. */
    function setMaxQuality(v) {
      store.set('cs.maxq', v);
      if (hls && hls.levels && hls.levels.length) {
        const cap = levelCapIndex(hls.levels, v);
        try {
          hls.autoLevelCapping = cap;
          const curH = hls.levels[hls.currentLevel] && hls.levels[hls.currentLevel].height;
          if (!hls.autoLevelEnabled && cap >= 0 && curH && curH > Number(v)) hls.currentLevel = -1;   // a manual pick above the limit goes back to automatic
        } catch { }
      }
      say(v === 'auto' ? 'Quality: automatic' : 'Quality up to ' + v + 'p' + (hls ? '' : ' (next video)'));
      renderPanel();
    }

    function setPanel() {
      const box = mk('div', 'cs-pbox');
      box.append(head('Volume & boost'));
      const v2 = mk('input', 'cs-vol cs-vol2', { type: 'range', min: '0', max: '300', step: '1', value: String(Math.round(volume * 100)), 'aria-label': 'Volume (up to 300%)' });
      const lab = mk('span', 'cs-vollabel2', null, Math.round(volume * 100) + '%');
      const sync = () => { v2.style.setProperty('--p', (Number(v2.value) / 3) + '%'); v2.classList.toggle('boost', Number(v2.value) > 100); lab.textContent = v2.value + '%'; lab.classList.toggle('boost', Number(v2.value) > 100); };
      v2.addEventListener('input', () => { setVolume(Number(v2.value) / 100, true); sync(); }); sync();
      box.append(mk('div', 'cs-opt vol', null, v2, lab));
      box.append(mk('div', 'cs-note', null, 'Above 100% the sound is amplified (up to 3×). Very loud on purpose — turn it up gradually.'));
      box.append(head('Speed'));
      for (const s of SPEEDS) box.append(row(s === 1 ? 'Normal' : s + '×', Math.abs(video.playbackRate - s) < 0.01, () => setSpeed(s)));
      if (links.length > 1) {
        box.append(head('Source'));
        links.forEach((l, i) => box.append(row(l.quality || l.name || ('Source ' + (i + 1)), i === cur, () => { triedSources.clear(); loadLink(i, { keepTime: true }); renderPanel(); }, l.name && l.quality ? l.name : '')));
      }
      if (cur >= 0 && links[cur] && links[cur].type !== 'dash') {
        box.append(head('Compatibility mode'));
        box.append(row(curTc ? 'On — converted to H.264 + AAC' : 'Off', curTc, () => { loadLink(cur, curTc ? { noCompat: true, keepTime: true } : { transcode: true, keepTime: true }); closePanel(); }));
        if (curTc) box.append(seg([['480p', 480], ['720p', 720], ['1080p', 1080]], tcQ, (v) => { tcQ = v; store.set('cs.tcq', v); loadLink(cur, { transcode: true, keepTime: true }); closePanel(); }));
        box.append(mk('div', 'cs-note', null, 'Turn this on if a video has no sound, stays black, or is an MKV/HEVC file. The PC converts it while you watch (uses CPU; the first seconds take a moment).'));
      }
      box.append(head('Highest quality'));
      const isAdaptive = !!(hls && hls.levels && hls.levels.length > 1);
      box.append(seg([['Auto', 'auto'], ['1080p', '1080'], ['720p', '720'], ['480p', '480']], maxQualityPref(store), (v) => setMaxQuality(v)));
      box.append(mk('div', 'cs-note', null, isAdaptive ? 'Caps the automatic picture quality of this stream. The levels listed under Quality still work when you pick one.' : 'When a video opens, the best source at or under this height is chosen. Lower heights use less data on slow connections.'));
      if (hls && hls.levels && hls.levels.length > 1) {
        box.append(head('Quality'));
        box.append(row('Auto', hls.autoLevelEnabled, () => { hls.currentLevel = -1; renderPanel(); }));
        hls.levels.map((lv, i) => [lv, i]).sort((a, b) => (b[0].height || 0) - (a[0].height || 0)).forEach(([lv, i]) =>
          box.append(row(lv.height ? lv.height + 'p' : Math.round((lv.bitrate || 0) / 1000) + ' kbps', !hls.autoLevelEnabled && hls.currentLevel === i, () => { hls.currentLevel = i; renderPanel(); })));
      }
      if (hls && hls.audioTracks && hls.audioTracks.length > 1) {
        box.append(head('Audio'));
        hls.audioTracks.forEach((a, i) => box.append(row(a.name || a.lang || ('Track ' + (i + 1)), hls.audioTrack === i, () => { hls.audioTrack = i; renderPanel(); })));
      }
      return box;
    }

    // ---------- "up next" card
    function showUpNext(auto) {
      if (!o.onNext) return;
      let left = auto ? 8 : 0;
      const label = mk('div', 'cs-un-l', null, o.nextLabel ? 'Next: ' + o.nextLabel : 'Next episode');
      const count = mk('div', 'cs-un-c');
      const go = () => { clearInterval(endedTimer); upNext.classList.remove('on'); o.onNext(); };
      const cancel = () => { clearInterval(endedTimer); upNext.classList.remove('on'); upNext.classList.add('dismissed'); };
      upNext.replaceChildren(label, count, mk('div', 'cs-un-b', null, mk('button', 'cs-pill', { type: 'button', onclick: go }, '▶ Play now'), mk('button', 'cs-pill ghost', { type: 'button', onclick: cancel }, auto ? 'Cancel' : 'Hide')));
      upNext.classList.add('on');
      clearInterval(endedTimer);
      if (auto) {
        count.textContent = 'Starting in ' + left + 's';
        endedTimer = setInterval(() => { left--; if (left <= 0) go(); else count.textContent = 'Starting in ' + left + 's'; }, 1000);
      }
    }

    // ---------- media events
    on(video, 'play', () => { setIcon(bPlay, 'pause'); bBig.replaceChildren(icon('pause')); root.classList.remove('cs-paused'); upNext.classList.remove('on'); startLoop(); showControls(); acquireWake(); });
    on(video, 'pause', () => { setIcon(bPlay, 'play'); bBig.replaceChildren(icon('play')); root.classList.add('cs-paused'); stopLoop(); showControls(); releaseWake(); });
    on(video, 'playing', () => { clearTimeout(loadWatch); setSpin(false); hideError(); checkAudioSoon(); });
    // ---------- slow connection: tell the viewer, nudge the stream, and drop one quality step if it keeps stalling
    let stallAt = 0, stallTimer = 0, stallStep = 0;
    function onStall() {
      if (destroyed || !stallAt || video.paused || video.ended) return;
      const secs = Math.round((Date.now() - stallAt) / 1000);
      statusEl.textContent = 'Buffering\u2026 ' + secs + ' s' + (secs > 12 ? ' \u00b7 slow connection' : ''); statusEl.classList.add('on');
      if (hls) {
        if (secs >= 6 && stallStep < 1) { stallStep = 1; try { hls.startLoad(video.currentTime); } catch { } }
        if (secs >= 14 && stallStep < 2 && hls.autoLevelEnabled && hls.levels && hls.levels.length > 1) {
          stallStep = 2; const lv = Math.max(0, (hls.currentLevel > 0 ? hls.currentLevel : hls.levels.length - 1) - 1);
          try { hls.nextLevel = lv; say('Slow connection \u2014 lowering the quality'); } catch { }
        }
      }
      stallTimer = setTimeout(onStall, 1000);
    }
    on(video, 'waiting', () => { if (!stallAt) { stallAt = Date.now(); stallStep = 0; clearTimeout(stallTimer); stallTimer = setTimeout(onStall, 4000); } });
    on(video, 'playing', () => { stallAt = 0; stallStep = 0; clearTimeout(stallTimer); statusEl.classList.remove('on'); });
    on(video, 'pause', () => { stallAt = 0; clearTimeout(stallTimer); });
    on(skipIntro, 'click', () => { seekTo(Math.min((video.duration || 0) - 5, video.currentTime + 85)); skipIntro.hidden = true; say('Skipped 85 s'); });
    cleanups.push(() => clearTimeout(stallTimer));
    on(video, 'waiting', () => setSpin(true)); on(video, 'seeking', () => { setSpin(true); draw(); });
    on(video, 'canplay', () => setSpin(false)); on(video, 'seeked', () => { setSpin(false); lastActiveKey = ''; draw(); });
    on(video, 'loadedmetadata', () => { draw(); applyVolume(); video.playbackRate = store.get('cs.speed', 1); });
    on(video, 'durationchange', () => draw()); on(video, 'progress', () => draw());
    on(video, 'timeupdate', () => { if (video.paused) draw(); });
    on(video, 'playing', () => { statusEl.classList.remove('on'); });
    on(video, 'ratechange', () => { if (panelKind === 'set') renderPanel(); });
    on(video, 'ended', () => { setIcon(bPlay, 'replay'); bBig.replaceChildren(icon('replay')); root.classList.add('cs-paused'); stopLoop(); showControls(); if (o.onNext && !upNext.classList.contains('dismissed')) showUpNext(true); });
    on(video, 'error', () => { if (video.getAttribute('src') && video._csFail) { const c = video.error; video._csFail(c && c.code, c && c.message); } });
    if (video.textTracks && video.textTracks.addEventListener) on(video.textTracks, 'addtrack', () => { if (panelKind === 'cc') renderPanel(); });
    on(document, 'visibilitychange', () => { if (document.visibilityState === 'visible' && !paused()) acquireWake(); });
    function acquireWake() { try { if (navigator.wakeLock && !wakeLock) navigator.wakeLock.request('screen').then((w) => { wakeLock = w; w.addEventListener('release', () => { wakeLock = null; }); }).catch(() => { }); } catch { } }
    function releaseWake() { try { if (wakeLock) wakeLock.release(); } catch { } wakeLock = null; }
    if (typeof ResizeObserver !== 'undefined') { const ro = new ResizeObserver(() => fitCaptions()); ro.observe(root); cleanups.push(() => ro.disconnect()); }

    // media keys / lock-screen controls
    try {
      if ('mediaSession' in navigator) {
        navigator.mediaSession.metadata = new MediaMetadata({ title: o.title, artwork: o.poster ? [{ src: o.poster }] : [] });
        const ms = navigator.mediaSession;
        ms.setActionHandler('play', () => safePlay(video)); ms.setActionHandler('pause', () => video.pause());
        ms.setActionHandler('seekbackward', () => skip(-10)); ms.setActionHandler('seekforward', () => skip(10));
        if (o.onNext) ms.setActionHandler('nexttrack', () => o.onNext());
      }
    } catch { }

    // ---------- public API
    applyVolume(); applyCaptionStyle(); draw(); root.classList.add('cs-paused'); setSpin(true);
    const api = {
      el: root, video,
      /** Hand over the playable links (and the captions the plugin found) and start the first one. */
      setSources(list, subs, startAt) {
        links = orderByQuality(list || [], maxQualityPref(store)); subsFromSource = (subs || []).filter((s) => s && s.url); triedSources.clear();
        if (!links.length) { showError('This extension found no playable links for this item.', false); return; }
        loadLink(0, { startAt: startAt || 0 });
        const pref = store.get('cs.sub.lang', '');
        if (pref === 'en' || pref === 'ar') {
          let started = false;
          const kick = () => { if (started || destroyed) return; started = true; selectLanguage(pref, true); };
          video.addEventListener('playing', () => setTimeout(kick, 800), { once: true });
          setTimeout(kick, 12000);
        }
      },
      showError(msg) { showError(msg, false); },
      setTitle(t) { paintTitle(t); try { if ('mediaSession' in navigator && navigator.mediaSession.metadata) navigator.mediaSession.metadata.title = t; } catch { } },
      setBusy(v) { setSpin(v); },
      /** Text under the spinner (e.g. which server is being asked); empty text hides it. */
      status(msg) { statusEl.textContent = msg || ''; statusEl.classList.toggle('on', !!msg); if (msg) { clearTimeout(spinTimer); spinner.classList.add('on'); } },
      destroy() {
        destroyed = true; clearTimeout(loadWatch); clearTimeout(idleTimer); clearTimeout(clickTimer); clearInterval(endedTimer); clearTimeout(spinTimer); clearTimeout(osdTimer); clearInterval(healthTimer);
        if (raf) cancelAnimationFrame(raf);
        cleanups.forEach((f) => { try { f(); } catch { } });
        destroyHls(); releaseWake();
        try { if (document.fullscreenElement === root) document.exitFullscreen(); } catch { }
        try { video.pause(); video.removeAttribute('src'); video.load(); } catch { }
        try { if (ctx) ctx.close(); } catch { }
        try { if (document.pictureInPictureElement === video) document.exitPictureInPicture(); } catch { }
        try { if ('mediaSession' in navigator) { navigator.mediaSession.metadata = null; } } catch { }
      },
      // exposed for tests / advanced use
      _t: { parseCues, cueNode, decodeBytes, setVolume, selectLanguage, searchOnline, adoptText, get track() { return track; }, get gainNode() { return gain; } }
    };
    return api;
  }
  window.CSPlayer = { create, parseCues, cueNode, decodeBytes, langKey };
})();
