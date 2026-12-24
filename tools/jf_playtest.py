#!/usr/bin/env python3
"""Time the real play path of a Jellyfin client: PlaybackInfo -> playlist -> first media bytes.   python3 tools/jf_playtest.py [base]"""
import json, sys, time, urllib.request, urllib.parse, re
B = (sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:8096').rstrip('/')
def get(p, method='GET', body=None, timeout=90, headers=None, raw=False):
    h = {'X-Emby-Authorization': 'MediaBrowser Client="t", Device="t", DeviceId="t", Version="1"'}; h.update(headers or {})
    r = urllib.request.Request(B + p if p.startswith('/') else p, data=json.dumps(body).encode() if body is not None else None, method=method, headers=h)
    if body is not None: r.add_header('Content-Type', 'application/json')
    t = time.time()
    try:
        x = urllib.request.urlopen(r, timeout=timeout); d = x.read(8000000 if not raw else 2048); return x.status, d, time.time() - t
    except urllib.error.HTTPError as e: return e.code, e.read()[:200], time.time() - t
    except Exception as e: return 0, str(e).encode(), time.time() - t
a = json.loads(get('/Users/AuthenticateByName', 'POST', {'Username': 'x', 'Pw': ''})[1]); UID = a['User']['Id']
def find(term, typ):
    c, d, _ = get('/Items?Recursive=true&IncludeItemTypes=%s&Limit=3&SearchTerm=%s&userId=%s' % (typ, urllib.parse.quote(term), UID)); it = json.loads(d)['Items']; return it[0] if it else None
titles = [('Inception', 'Movie'), ('Interstellar', 'Movie'), ('The Dark Knight', 'Movie'), ('Spider-Man: No Way Home', 'Movie'), ('Oppenheimer', 'Movie'), ('Breaking Bad', 'Series'), ('Naruto', 'Series')]
if len(sys.argv) > 2: titles = [(t, 'Series' if t.endswith('*') else 'Movie') for t in sys.argv[2:]]
ok = 0
for name, typ in titles:
    it = find(name.rstrip('*'), typ)
    if not it: print('%-28s not found' % name); continue
    iid = it['Id']
    if typ == 'Series':
        c, d, _ = get('/Shows/%s/Episodes?userId=%s' % (iid, UID)); eps = json.loads(d)['Items']
        if not eps: print(name, 'no episodes'); continue
        iid = next((e for e in eps if e.get('ParentIndexNumber') == 1 and e.get('IndexNumber') == 1), eps[0])['Id']
    t0 = time.time()
    c, d, dt1 = get('/Items/%s/PlaybackInfo?userId=%s' % (iid, UID), 'POST', {'DeviceProfile': {}})
    pb = json.loads(d) if c == 200 else {}
    ms = (pb.get('MediaSources') or [{}])[0]
    tc = ms.get('TranscodingUrl'); direct = ms.get('SupportsDirectPlay')
    url = tc or '/Videos/%s/stream?static=true&mediaSourceId=%s&api_key=refa3y' % (iid, ms.get('Id', iid))
    if tc and tc.startswith('/') is False: url = '/' + tc
    c2, d2, dt2 = get(url, headers={'Range': 'bytes=0-65535'}, raw=True)
    txt = d2[:60].decode('latin1', 'replace').replace('\n', ' ')
    seg = ''
    if c2 == 200 and d2.startswith(b'#EXTM3U'):
        lines = [l for l in get(url)[1].decode().splitlines() if l and not l.startswith('#')]
        if lines:
            u = urllib.parse.urljoin(B + url, lines[0])
            if '.m3u8' in lines[0] or 'playlist' in lines[0]:   # master -> media playlist
                m = get(u)[1].decode().splitlines(); l2 = [l for l in m if l and not l.startswith('#')]; u = urllib.parse.urljoin(u, l2[0]) if l2 else u
            c3, d3, dt3 = get(u, raw=True, headers={'Range': 'bytes=0-4095'}); seg = ' segment %s %.1fs %dB' % (c3, dt3, len(d3))
            if c3 in (200, 206) and len(d3) > 100: ok += 1
    elif c2 in (200, 206) and len(d2) > 100: ok += 1
    print('%-28s playbackinfo %s %.1fs | play %s %.1fs %r%s | total %.1fs' % (name, c, dt1, c2, dt2, txt, seg, time.time() - t0))
print('OK %d / %d' % (ok, len(titles)))
