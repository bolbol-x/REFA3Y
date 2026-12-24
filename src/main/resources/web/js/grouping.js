/* Groups search / home results the way a normal streaming app shows them:
 * "The Mentalist Season 1" ... "The Mentalist Season 7" (and the same show from other extensions) become ONE card called
 * "The Mentalist", using the newest season's poster.  Pure functions, no DOM, so they can be unit-tested in Node. */
'use strict';
(function () {
  const ORD = { first: 1, second: 2, third: 3, fourth: 4, fifth: 5, sixth: 6, seventh: 7, eighth: 8, ninth: 9, tenth: 10, one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9, ten: 10 };
  const AR_ORD = { 'الاول': 1, 'الأول': 1, 'اول': 1, 'الثاني': 2, 'الثانى': 2, 'الثانية': 2, 'الثالث': 3, 'الثالثة': 3, 'الرابع': 4, 'الرابعة': 4, 'الخامس': 5, 'الخامسة': 5, 'السادس': 6, 'السادسة': 6, 'السابع': 7, 'السابعة': 7, 'الثامن': 8, 'الثامنة': 8, 'التاسع': 9, 'التاسعة': 9, 'العاشر': 10, 'العاشرة': 10 };
  const ENW = Object.keys(ORD).join('|');
  const ARW = Object.keys(AR_ORD).join('|');
  const SEP = '(?:^|[\\s\\-–—:|(\\[,.])';
  // order matters: most specific first
  const SEASON_RES = [
    new RegExp(SEP + '(?:the\\s+)?(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b', 'iu'),
    new RegExp(SEP + 'seasons?\\s*[-:.]?\\s*(\\d{1,2}|' + ENW + ')(?![\\p{L}\\p{N}])', 'iu'),
    new RegExp(SEP + 's(\\d{1,2})(?:\\s*e\\d{1,3})?(?![\\p{L}\\p{N}])', 'iu'),
    new RegExp('(?:^|[\\s\\-–—:|(\\[,.])(?:ال)?موسم\\s*[-:]?\\s*(\\d{1,2}|' + ARW + ')(?![\\p{L}\\p{N}])', 'u'),
    new RegExp('(?:^|[\\s\\-–—:|(\\[,.])(?:ال)?موسم(?![\\p{L}\\p{N}])', 'u')   // "season" with no number: handled as unknown
  ];
  const NOISE = new RegExp('(?<![\\p{L}\\p{N}])(?:مسلسل|مسلسلات|فيلم|افلام|أفلام|انمي|أنمي|مترجم[ةه]?|مدبلج[ةه]?|كامل[ةه]?|اون\\s*لاين|أون\\s*لاين|اونلاين|مشاهدة|تحميل|الحلقة\\s*\\d+|حلقة\\s*\\d+|episode\\s*\\d+|watch|online|free|full\\s+(?:movie|series)|fhd|hd|4k|1080p|720p|480p|web-?dl|blu-?ray|brrip|hdrip|dvdrip|hdtv|x264|x265)(?![\\p{L}\\p{N}])', 'giu');

  function toNum(w) {
    if (w == null) return null;
    if (/^\d+$/.test(w)) return parseInt(w, 10);
    const lw = String(w).toLowerCase();
    return ORD[lw] || AR_ORD[w] || null;
  }
  function tidy(s) {
    return s.replace(/\s+/g, ' ').replace(/^[\s\-–—:|,.·]+|[\s\-–—:|,.·]+$/g, '').replace(/\(\s*\)|\[\s*\]/g, '').trim();
  }
  function normalize(s) {
    return String(s).toLowerCase().normalize('NFKD')
      .replace(/[\u064B-\u065F\u0670\u0640\u0300-\u036f]/g, '')
      .replace(/[أإآٱ]/g, 'ا').replace(/ى/g, 'ي').replace(/ة/g, 'ه')
      .replace(/&/g, ' and ')
      .replace(/[^\p{L}\p{N}\s]/gu, '').replace(/\s+/g, ' ').trim().replace(/^the /, '');
  }
  /** "Mentalist, The (2008) - Season 3 مترجم" -> { base:'Mentalist, The', norm:'mentalist the', season:3, year:2008 } */
  function parseTitle(name) {
    let s = String(name || '').normalize('NFC');
    let season = null;
    for (const re of SEASON_RES) {
      const m = re.exec(s);
      if (m) { season = m[1] !== undefined ? toNum(m[1]) : null; s = s.replace(m[0], ' '); if (season === null) season = -1; break; }
    }
    const ym = /[(\[](\d{4})[)\]]/.exec(s);
    const year = ym ? parseInt(ym[1], 10) : null;
    s = s.replace(/[(\[][^)\]]*[)\]]/g, ' ').replace(NOISE, ' ');
    s = s.replace(/(?:^|\s)(?:s\d{1,2}\s*)?e\d{1,3}(?![\p{L}\p{N}])/giu, ' ');
    if (season !== null) s = s.replace(/(?<![\p{L}\p{N}])(?:part|الجزء)\s*\d+/giu, ' ');
    let base = tidy(s), yr = year;
    const tm = /^(.+?)[\s(\-–—]+((?:19|20)\d{2})\)?$/.exec(base);   // "Dune 2021" -> year 2021
    if (tm) { base = tidy(tm[1]); if (!yr) yr = parseInt(tm[2], 10); }
    const inv = /^(.+),\s*the$/i.exec(base);                            // "Mentalist, The" -> "The Mentalist"
    if (inv) base = 'The ' + inv[1].trim();
    return { base, norm: normalize(base), season: season === -1 ? null : season, hadSeasonWord: season !== null, year: yr };
  }
  function classify(type, hasSeason) {
    const t = String(type || '').toLowerCase();
    if (hasSeason) return 'tv';
    if (/movie|film|فيلم/.test(t)) return 'mv';
    if (/tv|series|show|anime|cartoon|episode|مسلسل|انمي|drama|reality|documentary/.test(t)) return 'tv';
    return 'unk';
  }
  function hash(s) { let x = 5381; for (const c of s) x = ((x * 33) ^ c.codePointAt(0)) >>> 0; return x.toString(36); }

  /** entries: [{ item:{name,url,type,poster,year}, ext, rank }] -> groups sorted by relevance. */
  function groupItems(entries) {
    const tv = new Map(), mv = new Map(), unk = [];
    const lone = [];
    for (const e of entries) {
      const it = e.item || {};
      if (!it.url) continue;
      const t = parseTitle(it.name);
      const cls = classify(it.type, t.hadSeasonWord);
      const m = { ext: e.ext, url: it.url, name: it.name, base: t.base || String(it.name || '').trim(), season: t.season, hadSeasonWord: t.hadSeasonWord, poster: it.poster || '', year: it.year || t.year || null, rank: e.rank || 0, type: it.type || '', norm: t.norm };
      if (!t.norm) { lone.push([m]); continue; }
      if (cls === 'tv') (tv.get(t.norm) || tv.set(t.norm, []).get(t.norm)).push(m);
      else if (cls === 'mv') (mv.get(t.norm) || mv.set(t.norm, []).get(t.norm)).push(m);
      else unk.push(m);
    }
    for (const m of unk) {
      if (tv.has(m.norm)) tv.get(m.norm).push(m);
      else (mv.get(m.norm) || mv.set(m.norm, []).get(m.norm)).push(m);
    }
    const raw = [];   // [kind, members]
    for (const [, ms] of tv) raw.push(['tv', ms]);
    for (const [, ms] of mv) {   // remakes: same title, different year -> separate cards; year-less copies join the first
      const years = [...new Set(ms.map((m) => m.year).filter(Boolean))];
      if (years.length <= 1) { raw.push(['mv', ms]); continue; }
      const byYear = new Map(years.map((y) => [y, []]));
      for (const m of ms) (m.year ? byYear.get(m.year) : byYear.get(years[0])).push(m);
      for (const [, g] of byYear) raw.push(['mv', g]);
    }
    for (const l of lone) raw.push(['mv', l]);

    const groups = raw.map(([kind, all]) => {
      const seen = new Set();
      const members = all.filter((m) => { const k = m.ext + '|' + m.url; if (seen.has(k)) return false; seen.add(k); return true; });
      const bySeasonDesc = [...members].sort((a, b) => (b.season || -1) - (a.season || -1) || a.rank - b.rank);
      const newest = bySeasonDesc[0];
      const poster = (bySeasonDesc.find((m) => m.poster) || {}).poster || '';
      // display name: the most common spelling (case-insensitive), preferring the newest season's wording on ties
      const counts = new Map();
      for (const m of bySeasonDesc) { const k = m.base.toLowerCase(); counts.set(k, (counts.get(k) || 0) + 1); }
      let title = newest.base, best = counts.get(newest.base.toLowerCase()) || 0;
      for (const m of bySeasonDesc) { const c = counts.get(m.base.toLowerCase()); if (c > best) { best = c; title = m.base; } }
      const seasons = [...new Set(members.map((m) => m.season).filter((n) => n != null))].sort((a, b) => a - b);
      const years = members.map((m) => m.year).filter(Boolean);
      const types = members.map((m) => m.type).join(' ').toLowerCase();
      const isTv = kind === 'tv';
      return {
        id: hash(kind + '|' + (members[0].norm || members[0].url) + '|' + (isTv ? '' : (years[0] || ''))),
        kind, title, poster, year: years.length ? Math.min(...years) : null,
        label: isTv ? (/anime/.test(types) ? 'Anime' : 'TV Series') : 'Movie',
        seasons, members, rank: Math.min(...members.map((m) => m.rank))
      };
    });
    groups.sort((a, b) => a.rank - b.rank || b.members.length - a.members.length);
    return groups;
  }

  const api = { parseTitle, groupItems, normalize };
  if (typeof window !== 'undefined') window.Group = api;
  if (typeof module !== 'undefined') module.exports = api;
})();
