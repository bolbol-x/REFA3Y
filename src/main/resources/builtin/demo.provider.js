/*
 * CloudStreamPC - built-in DEMO extension  (and the living template for writing your own).
 * ---------------------------------------------------------------------------------------
 * An extension is a plain .js file. It runs inside its own sandboxed QuickJS engine and must call
 *     cloudstream.registerExtension({ ... })
 * exactly once. Every method may be normal OR async (return a value, a Promise, or use async/await).
 *
 * Available helpers (synchronous, no `await` needed):
 *   cloudstream.http(url, {method, headers, body|data, json})   -> {code, ok, headers, body, json}
 *   cloudstream.http.get(url, opts) / cloudstream.http.post(url, opts)
 *   cloudstream.getJson(url, opts)                              -> parsed JSON (throws if not JSON)
 *   cloudstream.parseHtml(html, baseUrl)                        -> doc with
 *        .select(css) -> [{tag,text,html,attrs}]   .selectFirst(css)
 *        .selectText(css) -> string[]              .selectAttr(css, "href") -> string[] (absolute URLs)
 *   cloudstream.log(...)                                        -> printed on the PC console
 *
 * Required methods and what they must return:
 *   getMainPage()      -> [{ title, items:[ {name, url, type, poster, year} ] }]      (home screen rows)
 *   search(query,page) -> [ {name, url, type, poster, year} ]
 *   load(url)          -> { title, description, poster, year, type,
 *                           episodes:[ {name, data, episode, season, poster} ] }     (movie = one episode)
 *   loadLinks(data)    -> [ {url, quality, headers:{Referer:"..."}, proxy:true} ]   (playable streams)
 *        `proxy:true` makes the PC fetch the stream for the viewer (also automatic when headers are set or for .m3u8)
 * Field names are forgiving: title/name, url/link, poster/posterUrl/image are all accepted.
 * `data` can be any string (or JSON-able value) - it is simply handed back to loadLinks().
 */
(function () {
  // Tiny SVG posters generated on the fly, so the demo works completely offline.
  function poster(title, c1, c2) {
    var words = String(title).split(' ');
    var lines = [], cur = '';
    words.forEach(function (w) { if ((cur + ' ' + w).trim().length > 14) { lines.push(cur.trim()); cur = w; } else cur += ' ' + w; });
    if (cur.trim()) lines.push(cur.trim());
    var text = lines.slice(0, 4).map(function (l, i) {
      return '<text x="150" y="' + (190 + i * 34) + '" font-size="26" font-family="Arial,sans-serif" font-weight="700" fill="#fff" text-anchor="middle">' +
        l.replace(/&/g, '&amp;').replace(/</g, '&lt;') + '</text>';
    }).join('');
    var svg = '<svg xmlns="http://www.w3.org/2000/svg" width="300" height="450" viewBox="0 0 300 450">' +
      '<defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="' + c1 + '"/><stop offset="1" stop-color="' + c2 + '"/></linearGradient></defs>' +
      '<rect width="300" height="450" fill="url(#g)"/><circle cx="150" cy="105" r="42" fill="rgba(255,255,255,.22)"/>' +
      '<polygon points="138,85 138,125 172,105" fill="#fff"/>' + text + '</svg>';
    return 'data:image/svg+xml;utf8,' + encodeURIComponent(svg);
  }

  var A = 'https://archive.org/download/';
  var V = 'https://test-videos.co.uk/vids/';
  var MOVIES = [
    { id: 'bbb', name: 'Big Buck Bunny', year: 2008, src: A + 'BigBuckBunny_124/Content/big_buck_bunny_720p_surround.mp4', c: ['#2e7d32', '#a5d6a7'],
      desc: 'A giant rabbit with a heart bigger than himself takes revenge on three bullying rodents. Blender Foundation, CC-BY.' },
    { id: 'sintel', name: 'Sintel', year: 2010, src: A + 'Sintel/sintel-2048-stereo_512kb.mp4', c: ['#b71c1c', '#ff8a65'],
      desc: 'A lonely young woman searches for the baby dragon she befriended. Blender Foundation, CC-BY.' },
    { id: 'ed', name: 'Elephants Dream', year: 2006, src: A + 'ElephantsDream/ed_1024_512kb.mp4', c: ['#4527a0', '#9575cd'],
      desc: 'Two strange characters explore a capricious and seemingly infinite machine. The first open movie. CC-BY.' },
    { id: 'tos', name: 'Tears of Steel', year: 2012, src: A + 'Tears-of-Steel/tears_of_steel_720p.mp4', c: ['#006064', '#4dd0e1'],
      desc: 'A group of warriors and scientists try to save the world from killer robots. Blender Foundation, CC-BY.' },
    { id: 'hls', name: 'Apple bipbop (HLS test stream)', year: 2016,
      src: 'https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_4x3/bipbop_4x3_variant.m3u8',
      c: ['#1565c0', '#90caf9'], desc: "Apple's public HLS test stream. Plays through the PC's proxy, proving m3u8 rewriting works." },
    { id: 'ar', name: 'حلم الفيل - فيلم تجريبي', year: 2006, src: A + 'ElephantsDream/ed_1024_512kb.mp4', c: ['#ef6c00', '#ffcc80'],
      desc: 'عنصر تجريبي باسم عربي لاختبار عرض النصوص من اليمين إلى اليسار. (نفس فيديو Elephants Dream)' }
  ];
  var SERIES = {
    id: 'series', name: 'Demo Series: Short Clips', year: 2013, c: ['#6a1b9a', '#f48fb1'],
    desc: 'A three-episode demo series (short open-license sample clips) showing how seasons and episodes look.',
    episodes: [
      { name: 'Bunny', src: V + 'bigbuckbunny/mp4/h264/360/Big_Buck_Bunny_360_10s_1MB.mp4' },
      { name: 'Sintel', src: V + 'sintel/mp4/h264/360/Sintel_360_10s_1MB.mp4' },
      { name: 'Flower', src: 'https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4' }
    ]
  };

  function toItem(m) {
    return { name: m.name, url: 'demo:' + m.id, type: m.id === 'series' ? 'TvSeries' : 'Movie', poster: poster(m.name, m.c[0], m.c[1]), year: m.year };
  }
  function find(id) {
    if (id === 'series') return SERIES;
    for (var i = 0; i < MOVIES.length; i++) if (MOVIES[i].id === id) return MOVIES[i];
    return null;
  }

  cloudstream.registerExtension({
    name: 'Demo (built-in)',
    internalName: 'demo',
    language: 'en',
    types: ['Movie', 'TvSeries'],
    tvTypes: ['Movie', 'TvSeries'],
    description: 'Public-domain / open-license sample videos. Use it to check that everything works.',

    // 1) Home page rows
    getMainPage: function () {
      return [
        { title: 'Open movies', items: MOVIES.slice(0, 4).map(toItem) },
        { title: 'Streaming tests (HLS) & Arabic', items: [MOVIES[4], MOVIES[5]].map(toItem) },
        { title: 'Series', items: [toItem(SERIES)] }
      ];
    },

    // 2) Search (async is fine too: `async search(q) { const r = await ...; }`)
    search: async function (query, page) {
      var q = String(query || '').toLowerCase().trim();
      cloudstream.log('demo search for "' + q + '"');
      var all = MOVIES.concat([SERIES]);
      return all.filter(function (m) { return !q || m.name.toLowerCase().indexOf(q) >= 0 || m.desc.toLowerCase().indexOf(q) >= 0; }).map(toItem);
    },

    // 3) Details page
    load: function (url) {
      var id = String(url).replace(/^demo:/, '');
      var m = find(id);
      if (!m) throw new Error('Unknown demo item: ' + url);
      var item = toItem(m);
      if (m.episodes) {
        return {
          title: m.name, description: m.desc, poster: item.poster, year: m.year, type: 'TvSeries',
          episodes: m.episodes.map(function (e, i) { return { name: e.name, season: 1, episode: i + 1, data: 'demo-ep:' + i, poster: item.poster }; })
        };
      }
      return { title: m.name, description: m.desc, poster: item.poster, year: m.year, type: 'Movie',
               episodes: [{ name: m.name, data: 'demo-movie:' + m.id }] };
    },

    // 4) Playable links for one episode (what `data` was in load())
    loadLinks: function (data) {
      data = String(data);
      if (data.indexOf('demo-movie:') === 0) {
        var m = find(data.slice(11));
        return [{ url: m.src, quality: m.src.indexOf('.m3u8') > 0 ? 'Auto (HLS)' : 'SD', proxy: true }];
      }
      if (data.indexOf('demo-ep:') === 0) {
        return [{ url: SERIES.episodes[parseInt(data.slice(8), 10)].src, quality: '360p', proxy: true }];
      }
      throw new Error('Unknown data: ' + data);
    }
  });
})();
