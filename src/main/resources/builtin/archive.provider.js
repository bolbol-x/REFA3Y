/*
 * Built-in extension: Internet Archive (archive.org) - public-domain films, classic TV and cartoons.
 * A real, working example of an extension that talks to a JSON API (cloudstream.getJson) and that honours the
 * home-screen filter chip: getMainPage(page, filter) and search(query, page, filter) receive
 * 'all' | 'movies' | 'tv' | 'anime' | 'arabic' | 'hindi'.
 * Content availability and licensing are decided by archive.org; check the item page if unsure.
 */
(function () {
  var API = 'https://archive.org';
  var MB = 1000000;
  // Only real, watchable videos: skips 1-minute clips, trailers, ads and adult material.
  var BASE_Q = 'mediatype:movies AND -access-restricted-item:true AND -subject:(adult OR xxx OR erotica OR sexploitation OR nudity OR trailer OR commercial OR commercials OR hentai OR ecchi) ' +
    'AND -title:(sex OR porn OR xxx OR erotic OR nude OR trailer OR commercial OR hentai OR ecchi OR harem OR uncensored)';
  var CLASSIC = '(collection:feature_films OR collection:classic_tv OR collection:animationandcartoons)';
  function big(min) { return 'item_size:[' + (min * MB) + ' TO 999999999999]'; }

  var MOVIES = [
    { title: '🎬 Popular movies', q: 'collection:feature_films AND ' + big(250) },
    { title: '🎬 Comedies', q: 'collection:feature_films AND subject:comedy AND ' + big(200) },
    { title: '🎬 Sci-fi & horror classics', q: 'collection:SciFi_Horror AND ' + big(200) },
    { title: '🎬 Film noir & crime', q: 'collection:feature_films AND (subject:"film noir" OR subject:crime) AND ' + big(200) },
    { title: '🎬 Westerns', q: 'collection:feature_films AND subject:western AND ' + big(200) },
    { title: '🎬 Silent-era classics', q: 'collection:feature_films AND subject:silent AND ' + big(120) }
  ];
  var TV = [
    { title: '📺 Classic TV shows', q: 'collection:classic_tv AND ' + big(120), type: 'TvSeries' },
    { title: '📺 TV westerns', q: 'collection:classic_tv AND subject:western AND ' + big(120), type: 'TvSeries' },
    { title: '📺 TV comedy & sitcoms', q: 'collection:classic_tv AND (subject:comedy OR subject:sitcom) AND ' + big(120), type: 'TvSeries' },
    { title: '📺 Sci-fi & mystery TV', q: 'collection:classic_tv AND (subject:"science fiction" OR subject:mystery OR subject:suspense) AND ' + big(120), type: 'TvSeries' }
  ];
  var TOONS = [{ title: '🎨 Classic cartoons', q: 'collection:animationandcartoons AND ' + big(60), type: 'Cartoon' }];
  var ANIME = [{ title: '🎌 Anime & Japanese animation', q: CLASSIC + ' AND (subject:anime OR subject:manga OR title:anime) AND ' + big(60), type: 'Anime' }];
  var ARABIC = [{ title: 'Arabic films & series', q: CLASSIC + ' AND language:(Arabic OR ara) AND ' + big(100), type: null }];
  var HINDI = [{ title: 'Hindi films & series', q: CLASSIC + ' AND language:(Hindi OR hin) AND ' + big(100), type: null }];

  function enc(s) { return encodeURIComponent(s); }
  function arr(v) { return v === undefined || v === null ? [] : (Array.isArray(v) ? v : [v]); }
  function findUrl(q, rows, page) {
    return API + '/advancedsearch.php?q=' + enc('(' + q + ') AND ' + BASE_Q) +
      '&fl[]=identifier&fl[]=title&fl[]=year&fl[]=collection&fl[]=subject&fl[]=language&sort[]=' + enc('downloads desc') +
      '&rows=' + rows + '&page=' + (page || 1) + '&output=json';
  }
  function docsOf(r) { return (r && r.response && r.response.docs) || []; }
  function find(q, rows, page) { return docsOf(cloudstream.getJson(findUrl(q, rows, page), { timeout: 20000 })); }
  function guessType(d) {
    var c = arr(d.collection).join(' ').toLowerCase(), s = arr(d.subject).join(' ').toLowerCase();
    if (/anime|manga/.test(s)) return 'Anime';
    if (/classic_tv/.test(c)) return 'TvSeries';
    if (/animationandcartoons/.test(c) || /cartoon/.test(s)) return 'Cartoon';
    return 'Movie';
  }
  function guessLang(d) {
    var l = arr(d.language).join(' ').toLowerCase();
    if (/arab|^ara|\bara\b/.test(l)) return 'ar';
    if (/hindi|\bhin\b/.test(l)) return 'hi';
    return 'en';
  }
  function toItem(d, type) {
    return {
      name: String(arr(d.title)[0] || d.identifier), url: d.identifier, type: type || guessType(d),
      poster: API + '/services/img/' + d.identifier, year: parseInt(d.year, 10) || undefined, lang: guessLang(d)
    };
  }
  function rowsFor(filter) {
    switch (filter) {
      case 'movies': return MOVIES;
      case 'tv': return TV.concat(TOONS);
      case 'anime': return ANIME;
      case 'arabic': return ARABIC;
      case 'hindi': return HINDI;
      default: return MOVIES.slice(0, 4).concat(TV.slice(0, 3), TOONS);
    }
  }

  // ---- files of one item
  function secs(f) {
    var l = String(f.length || '');
    if (!l) return 0;
    if (l.indexOf(':') > -1) return l.split(':').reduce(function (a, p) { return a * 60 + (parseFloat(p) || 0); }, 0);
    return parseFloat(l) || 0;
  }
  function isVideo(f) {
    return /\.(mp4|m4v|webm|ogv)$/i.test(f.name) && !/_thumb|_small|sample|trailer/i.test(f.name) && f.source !== 'metadata';
  }
  function baseOf(name) {
    return name.replace(/\.[^.\/]+$/, '').replace(/[ _.-]*(512kb|256kb|64kb|ia|h264|hq|lq|smaller\d*|\(\d+\))$/i, '');
  }
  function natural(a, b) {
    var ax = a.match(/\d+|\D+/g) || [], bx = b.match(/\d+|\D+/g) || [];
    for (var i = 0; i < Math.min(ax.length, bx.length); i++) {
      var x = ax[i], y = bx[i];
      if (x === y) continue;
      if (/^\d/.test(x) && /^\d/.test(y)) return (parseInt(x, 10) - parseInt(y, 10)) || (x < y ? -1 : 1);
      return x < y ? -1 : 1;
    }
    return ax.length - bx.length;
  }
  function pretty(name) {
    return name.replace(/^.*\//, '').replace(/[_]+/g, ' ').replace(/\s{2,}/g, ' ').trim();
  }

  cloudstream.registerExtension({
    name: 'Internet Archive (public domain)',
    internalName: 'archive',
    language: 'en',
    types: ['Movie', 'TvSeries', 'Cartoon', 'Anime'],
    tvTypes: ['Movie', 'TvSeries'],
    description: 'Public-domain movies, classic TV shows and cartoons from archive.org (full-length only, no clips).',

    getMainPage: function (page, filter) {
      var rows = rowsFor(filter || 'all');
      // all rows are fetched at the same time, so the home page takes one round-trip instead of one per row
      var results = cloudstream.getJsonAll(rows.map(function (row) { return findUrl(row.q, 18); }), { timeout: 20000 });
      var out = [];
      rows.forEach(function (row, i) {
        var items = docsOf(results[i]).map(function (d) { return toItem(d, row.type || undefined); });
        if (items.length) out.push({ title: row.title, items: items });
      });
      if (!out.length && (!filter || filter === 'all' || filter === 'movies' || filter === 'tv')) throw new Error('archive.org did not answer (slow or no internet) - press Refresh home to try again');
      return out;
    },

    search: function (query, page, filter) {
      var q = String(query).replace(/["():\[\]]/g, ' ').trim();
      if (!q) return [];
      var scope;
      switch (filter) {
        case 'movies': scope = '(collection:feature_films OR collection:SciFi_Horror OR collection:opensource_movies) AND ' + big(120); break;
        case 'tv': scope = '(collection:classic_tv OR collection:animationandcartoons) AND ' + big(60); break;
        case 'anime': scope = CLASSIC + ' AND (subject:anime OR title:anime OR subject:manga) AND ' + big(40); break;
        case 'arabic': scope = CLASSIC + ' AND language:(Arabic OR ara) AND ' + big(60); break;
        case 'hindi': scope = CLASSIC + ' AND language:(Hindi OR hin) AND ' + big(60); break;
        default: scope = '(collection:feature_films OR collection:classic_tv OR collection:animationandcartoons OR collection:SciFi_Horror OR collection:opensource_movies) AND ' + big(60);
      }
      return find('(title:(' + q + ') OR subject:(' + q + ') OR creator:(' + q + ')) AND ' + scope, 30, page).map(function (d) { return toItem(d); });
    },

    load: function (id) {
      var m = cloudstream.getJson(API + '/metadata/' + enc(id), { timeout: 25000 });
      if (!m || !m.metadata) throw new Error('Item not found on archive.org: ' + id);
      var md = m.metadata;
      var title = String(arr(md.title)[0] || id);
      var desc = arr(md.description).join(' ');
      desc = desc ? desc.replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ').trim() : '';
      var files = (m.files || []).filter(isVideo);
      // browser-friendly derivatives (h.264 mp4) when archive.org made them
      var derived = files.filter(function (f) { return /h\.264|mpeg4/i.test(f.format || ''); });
      if (derived.length) files = derived;
      // drop 1-minute clips / bumpers when the item also has real episodes
      if (files.some(function (f) { return secs(f) >= 600; })) files = files.filter(function (f) { return secs(f) === 0 || secs(f) >= 150; });
      if (!files.length) throw new Error('This archive.org item has no video that a browser can play (it may be restricted or use an unsupported format).');

      var groups = {}, order = [];
      files.forEach(function (f) {
        var k = baseOf(f.name);
        if (!groups[k]) { groups[k] = []; order.push(k); }
        groups[k].push({ name: f.name, size: parseInt(f.size, 10) || 0 });
      });
      order.sort(natural);
      var cats = arr(md.collection).join(' ').toLowerCase();
      var eps;
      if (order.length === 1) {
        eps = [{ name: title, data: { id: id, files: groups[order[0]] } }];
      } else {
        eps = order.slice(0, 300).map(function (k, i) {
          var nm = pretty(k), se = nm.match(/s(\d{1,2})[ ._-]*e(\d{1,3})/i) || nm.match(/\b(\d{1,2})x(\d{2,3})\b/i);
          return { name: nm, season: se ? parseInt(se[1], 10) : 1, episode: se ? parseInt(se[2], 10) : i + 1, data: { id: id, files: groups[k] } };
        });
      }
      return {
        title: title, description: desc.slice(0, 1200), poster: API + '/services/img/' + id,
        year: parseInt(md.year || String(md.date || '').slice(0, 4), 10) || undefined,
        type: eps.length > 1 ? 'TvSeries' : (/animationandcartoons/.test(cats) ? 'Cartoon' : 'Movie'), episodes: eps
      };
    },

    loadLinks: function (data) {
      if (typeof data === 'string') { try { data = JSON.parse(data); } catch (e) { throw new Error('Bad episode data'); } }
      var list = data.files || (data.file ? [{ name: data.file, size: 0 }] : []);
      if (!list.length) throw new Error('No file to play');
      list = list.slice().sort(function (x, y) {
        var mx = /\.(mp4|m4v)$/i.test(x.name) ? 1 : 0, my = /\.(mp4|m4v)$/i.test(y.name) ? 1 : 0;
        return (my - mx) || (y.size - x.size);      // mp4 first, then the biggest (best quality) file
      });
      return list.map(function (f, i) {
        var mb = f.size ? ' · ' + Math.round(f.size / MB) + ' MB' : '';
        var kind = /\.webm$|\.ogv$/i.test(f.name) ? 'WebM/Ogg' : 'MP4';
        return { url: API + '/download/' + enc(data.id) + '/' + f.name.split('/').map(enc).join('/'), quality: (i === 0 ? 'Best ' : '') + kind + mb, proxy: true };
      });
    }
  });
})();
