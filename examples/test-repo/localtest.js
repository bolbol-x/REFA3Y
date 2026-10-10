// Example extension that scrapes a tiny local web page + JSON API. Uses http, parseHtml, getJson and async/await.
const BASE = 'http://localhost:9099';
cloudstream.registerExtension({
  name: 'Local Test (scraper)', internalName: 'localtest', language: 'ar',
  types: ['Movie', 'TvSeries'], tvTypes: ['Movie', 'TvSeries'], description: 'Scrapes examples/test-repo/site.html',
  async getMainPage() {
    const r = cloudstream.http.get(BASE + '/site.html');
    if (!r.ok) throw new Error('site returned ' + r.code);
    const doc = cloudstream.parseHtml(r.body, BASE + '/');
    const items = doc.select('li.item').map(li => ({
      name: li.selectFirst('a').text, url: li.selectFirst('a').attrs.href, poster: li.selectAttr('img', 'src')[0]
    }));
    const j = await Promise.resolve(cloudstream.getJson(BASE + '/api.json'));
    return [{ title: 'Scraped from HTML', items }, { title: 'From JSON API', items: j.items }, { name: 'Loose item', url: 'loose:1' }];
  },
  async search(q) {
    const doc = cloudstream.parseHtml(cloudstream.http(BASE + '/site.html').body, BASE + '/');
    return doc.select('li.item a').filter(a => a.text.toLowerCase().includes(q.toLowerCase())).map(a => ({ title: a.text, link: a.attrs.href }));
  },
  load(url) {
    return { name: 'Loaded ' + url, plot: 'desc', image: BASE + '/img/x.png', year: 2024,
      episodes: [{ title: 'Ep A', data: { file: 'blob.bin', q: 1 }, ep: 1, season: 1 }, { name: 'Ep B', data: { file: 'blob.bin', q: 2 } }] };
  },
  loadLinks(data) {
    // data arrives as the same object load() gave us
    return [{ url: BASE + '/' + data.file, quality: 720, headers: { Referer: 'https://example.com/' } }, BASE + '/blob.bin'];
  }
});
