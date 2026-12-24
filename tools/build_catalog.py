#!/usr/bin/env python3
"""Builds web/data/catalog.json: poster + short description for every title in catalog_lists.py, taken from Wikipedia
(MediaWiki batch API, 20 titles per request).  Run:  python3 tools/build_catalog.py   (needs internet; results cached in tools/wiki_cache.json)"""
import json, os, re, sys, time, urllib.parse, urllib.request, urllib.error
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from catalog_lists import COLLECTIONS

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE_F = os.path.join(HERE, 'wiki_cache.json')
OUT_F = os.path.join(HERE, '..', 'src', 'main', 'resources', 'web', 'data', 'catalog.json')
UA = {'User-Agent': 'REFA3Y-catalog-builder/1.0 (personal media app; one-off build script)'}
cache = json.load(open(CACHE_F)) if os.path.exists(CACHE_F) else {}   # requested title -> page dict | {"missing": true}

def get(url):
    for i in range(8):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=30) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            wait = int(e.headers.get('retry-after') or 0) if e.code == 429 else 0
            time.sleep(max(wait, 2) + i)
        except Exception:
            time.sleep(2 + i)
    return None

def fetch(titles):
    titles = [t for t in dict.fromkeys(titles) if t not in cache]
    for i in range(0, len(titles), 20):
        batch = titles[i:i + 20]
        q = {'action': 'query', 'format': 'json', 'formatversion': 2, 'prop': 'pageimages|extracts|description', 'piprop': 'thumbnail', 'pithumbsize': 400,
             'pilimit': 'max', 'pilicense': 'any', 'exintro': 1, 'explaintext': 1, 'exlimit': 'max', 'exsentences': 3, 'redirects': 1, 'titles': '|'.join(batch)}
        d = get('https://en.wikipedia.org/w/api.php?' + urllib.parse.urlencode(q))
        if not d: print('batch failed', batch[:2]); continue
        qq = d.get('query', {})
        final = {}
        for t in batch: final[t] = t
        for n in qq.get('normalized', []): 
            for t in batch:
                if final[t] == n['from']: final[t] = n['to']
        for n in qq.get('redirects', []):
            for t in batch:
                if final[t] == n['from']: final[t] = n['to']
        pages = {p['title']: p for p in qq.get('pages', [])}
        for t in batch:
            p = pages.get(final[t])
            cache[t] = {'missing': True} if (not p or p.get('missing')) else {
                'title': p['title'], 'thumb': (p.get('thumbnail') or {}).get('source', ''), 'desc': p.get('description', ''), 'extract': p.get('extract', '')}
        json.dump(cache, open(CACHE_F, 'w'))
        print('fetched', min(i + 20, len(titles)), '/', len(titles), flush=True)
        time.sleep(0.5)

def parse(item):
    title, year = item[0], item[1]
    override, tv = None, False
    if len(item) > 2:
        override = item[2]
        if override.endswith('|tv'): override, tv = override[:-3], True
    if override: c = [override]
    elif tv: c = [title + ' (TV series)', title]
    else: c = [f'{title} ({year} film)', f'{title} (film)', f'{title} ({year} animated film)', f'{title} ({year} American film)', title]
    return title, year, tv, c

def year_ok(p, year):
    txt = (p.get('desc') or '') + ' ' + (p.get('extract') or '')
    return any(str(y) in txt for y in (year, year - 1, year + 1))

def pick(item):
    title, year, tv, cands = parse(item)
    for c in cands:
        p = cache.get(c)
        if p and not p.get('missing') and p.get('thumb') and (tv or year_ok(p, year)): return p, c
    return None, None

SCACHE = {}
def search(q):
    if q in SCACHE: return SCACHE[q]
    r = _search(q); SCACHE[q] = r; return r

def _search(q):
    d = get('https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=3&srsearch=' + urllib.parse.quote(q))
    return [x['title'] for x in (d or {}).get('query', {}).get('search', [])]

UNRELEASED = re.compile(r'\b(upcoming|is scheduled|will be released|is set to be released|in production|in development|is set for release)\b', re.I)

if __name__ == '__main__':
    items = [(ck, fn, it) for ck, c in COLLECTIONS.items() for fn, its in c['franchises'] for it in its]
    # staged: most likely page title first; later candidates / search only for what is still unmatched
    for stage in range(5):
        todo = [parse(it)[3][stage] for _, _, it in items if not pick(it)[0] and len(parse(it)[3]) > stage]
        if todo: fetch(todo)
    extra = []
    for ck, fn, it in items:
        if not pick(it)[0]:
            title, year, tv, _ = parse(it)
            extra += search(f'{title} {year} {"television series" if tv else "film"}'); time.sleep(0.4)
    if extra: fetch(extra)
    out = {'generated': time.strftime('%Y-%m-%d'), 'collections': {ck: {'name': c['name'], 'tagline': c['tagline'], 'franchises': []} for ck, c in COLLECTIONS.items()}}
    missing, dropped = [], []
    for ck, fn, it in items:
        title, year, tv, cands = parse(it)
        p, page = pick(it)
        if not p:   # try the search results
            for t in search(f'{title} {year} {"television series" if tv else "film"}'):
                q = cache.get(t)
                if q and not q.get('missing') and q.get('thumb') and (tv or year_ok(q, year)) and re.sub(r'[^a-z0-9]','',title.lower())[:8] in re.sub(r'[^a-z0-9]','',q['title'].lower()): p, page = q, t; break
        fr = out['collections'][ck]['franchises']
        if not fr or fr[-1]['name'] != fn: fr.append({'name': fn, 'items': []})
        if not p: missing.append((ck, title, year)); rec = {'title': title, 'year': year, 'poster': '', 'type': 'tv' if tv else 'movie'}
        else:
            ex = p.get('extract') or ''
            if year >= 2026 and UNRELEASED.search(ex[:500]): dropped.append((ck, title, year)); continue
            about = ex.strip().split('\n')[0]
            if len(about) > 240: about = about[:240].rsplit(' ', 1)[0] + '…'
            rec = {'title': title, 'year': year, 'poster': p['thumb'].split('?')[0], 'type': 'tv' if tv else 'movie', 'about': about}
        fr[-1]['items'].append(rec)
    for c in out['collections'].values():
        for f in c['franchises']: f['items'].sort(key=lambda x: x['year'])
        c['franchises'] = [f for f in c['franchises'] if f['items']]
    os.makedirs(os.path.dirname(OUT_F), exist_ok=True)
    json.dump(out, open(OUT_F, 'w'), ensure_ascii=False, separators=(',', ':'))
    print('items', len(items), 'no-poster', len(missing), 'dropped-unreleased', len(dropped))
    print('NO POSTER:', missing)
    print('DROPPED:', dropped)
