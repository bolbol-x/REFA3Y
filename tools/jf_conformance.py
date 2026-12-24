#!/usr/bin/env python3
"""Pretends to be a Jellyfin client (Litefin / Findroid / Swiftfin / jellyfin-web style calls) and checks every answer:
status, JSON type and shape, speed.   python3 tools/jf_conformance.py [http://127.0.0.1:8096]"""
import json, sys, time, urllib.request, urllib.parse, concurrent.futures as cf
BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:8096').rstrip('/')
AUTH = 'MediaBrowser Client="Litefin", Device="LG TV", DeviceId="conf-test", Version="1.0.0"'
TOKEN = ''
bad = []; rows = []
def call(method, path, body=None, headers=None, timeout=60, raw=False):
    h = {'X-Emby-Authorization': AUTH + (', Token="%s"' % TOKEN if TOKEN else ''), 'Accept': 'application/json'}
    if body is not None: h['Content-Type'] = 'application/json'
    h.update(headers or {})
    req = urllib.request.Request(BASE + path, data=(json.dumps(body).encode() if body is not None else None), method=method, headers=h)
    t = time.time()
    class NoRedir(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k): return None
    op = urllib.request.build_opener(NoRedir)
    try:
        r = op.open(req, timeout=timeout); code = r.status; data = r.read(2_000_000 if not raw else 4096); ct = r.headers.get('Content-Type', ''); loc = r.headers.get('Location')
    except urllib.error.HTTPError as e:
        code = e.code; data = e.read(); ct = e.headers.get('Content-Type', ''); loc = e.headers.get('Location')
    except Exception as e:
        return 0, str(e).encode(), '', time.time() - t, None
    return code, data, ct, time.time() - t, loc
def check(name, method, path, expect='json', want=None, body=None, ok_codes=(200,), slow=4.0, headers=None):
    code, data, ct, dt, loc = call(method, path, body, headers)
    problems = []
    if code not in ok_codes: problems.append('HTTP %s' % code)
    js = None
    if expect in ('json', 'list', 'items', 'obj') and code in (200,):
        try: js = json.loads(data)
        except Exception: problems.append('not JSON (%s) %r' % (ct, data[:60]))
        if js is not None:
            if expect == 'list' and not isinstance(js, list): problems.append('expected array, got %s' % type(js).__name__)
            if expect == 'items' and not (isinstance(js, dict) and isinstance(js.get('Items'), list) and 'TotalRecordCount' in js): problems.append('expected {Items,TotalRecordCount}')
            if expect == 'obj' and not isinstance(js, dict): problems.append('expected object')
            if want and isinstance(js, dict):
                for k in want:
                    if k not in js: problems.append('missing key ' + k)
    if dt > slow: problems.append('slow %.1fs' % dt)
    rows.append((name, code, round(dt, 2), problems))
    if problems: bad.append((name, method + ' ' + path, problems))
    return js, code, data, loc

pub, *_ = check('public info', 'GET', '/System/Info/Public', 'obj', ['Id', 'ServerName', 'Version', 'ProductName'])
check('ping', 'GET', '/System/Ping', 'text')
check('branding', 'GET', '/Branding/Configuration', 'obj')
check('quickconnect enabled', 'GET', '/QuickConnect/Enabled', 'json')
check('users public', 'GET', '/Users/Public', 'list')
auth, *_ = check('auth by name', 'POST', '/Users/AuthenticateByName', 'obj', ['AccessToken', 'User', 'ServerId'], body={'Username': 'REFA3Y', 'Pw': ''})
UID = ''
if auth: TOKEN = auth['AccessToken']; UID = auth['User']['Id']
for p in ('/Users/Me', '/Users/%s' % UID): check('user ' + p, 'GET', p, 'obj', ['Id', 'Name', 'Policy', 'Configuration'])
check('system info', 'GET', '/System/Info', 'obj', ['Version', 'Id'])
check('system config', 'GET', '/System/Configuration', 'obj')
check('user config get', 'GET', '/Users/Configuration?userId=%s' % UID, 'obj')
check('user config post', 'POST', '/Users/Configuration?userId=%s' % UID, 'none', body={'PlayDefaultAudioTrack': True}, ok_codes=(200, 204))
check('user config post (old path)', 'POST', '/Users/%s/Configuration' % UID, 'none', body={'PlayDefaultAudioTrack': True}, ok_codes=(200, 204))
check('display prefs', 'GET', '/DisplayPreferences/usersettings?userId=%s&client=emby' % UID, 'obj')
check('display prefs post', 'POST', '/DisplayPreferences/usersettings?userId=%s&client=emby' % UID, 'none', body={'Id': 'usersettings'}, ok_codes=(200, 204))
check('capabilities', 'POST', '/Sessions/Capabilities/Full', 'none', body={'PlayableMediaTypes': ['Video']}, ok_codes=(200, 204))
check('sessions', 'GET', '/Sessions', 'list')
check('localization cultures', 'GET', '/Localization/Cultures', 'list')
check('localization countries', 'GET', '/Localization/Countries', 'list')
check('localization options', 'GET', '/Localization/Options', 'list')
check('plugins', 'GET', '/Plugins', 'list')
check('scheduled tasks', 'GET', '/ScheduledTasks', 'list')
check('syncplay list', 'GET', '/SyncPlay/List', 'list')
check('litefin plugin probe (404 is fine)', 'GET', '/Litefin/Hero', 'none', ok_codes=(200, 204, 404))
views, *_ = check('views', 'GET', '/UserViews?userId=%s' % UID, 'items')
views2, *_ = check('views (old path)', 'GET', '/Users/%s/Views' % UID, 'items')
Q = '&userId=%s&Fields=PrimaryImageAspectRatio,Overview,Genres,ProductionYear,MediaSources,ChildCount,Studios,People,Taglines,OfficialRating,CommunityRating,DateCreated&EnableImageTypes=Primary,Backdrop,Thumb,Logo&ImageTypeLimit=1' % UID
check('resume', 'GET', '/UserItems/Resume?Limit=12&MediaTypes=Video&Recursive=true' + Q, 'items')
check('resume (old path)', 'GET', '/Users/%s/Items/Resume?Limit=12&MediaTypes=Video' % UID, 'items')
check('resume audio', 'GET', '/UserItems/Resume?Limit=12&MediaTypes=Audio' + Q, 'items')
check('next up', 'GET', '/Shows/NextUp?Limit=20' + Q, 'items')
check('upcoming', 'GET', '/Shows/Upcoming?Limit=20' + Q, 'items')
check('latest all', 'GET', '/Items/Latest?Limit=16' + Q, 'list')
check('filters', 'GET', '/Items/Filters?IncludeItemTypes=Movie&Recursive=true&userId=%s' % UID, 'obj', ['Genres', 'Tags', 'OfficialRatings', 'Years'])
check('filters2', 'GET', '/Items/Filters2?IncludeItemTypes=Movie&Recursive=true&userId=%s' % UID, 'obj', ['Genres', 'Tags'])
for n, p in (('genres', '/Genres'), ('studios', '/Studios'), ('persons', '/Persons'), ('artists', '/Artists'), ('album artists', '/Artists/AlbumArtists'), ('music genres', '/MusicGenres'), ('playlists', '/Playlists'), ('collections', '/Collections'), ('thumbnails', '/Items/Thumbnails')):
    check(n, 'GET', p + '?Limit=10&Recursive=true&userId=%s' % UID, 'items')
check('search hints', 'GET', '/Search/Hints?searchTerm=inception&Limit=10&userId=%s' % UID, 'obj', ['SearchHints', 'TotalRecordCount'])
check('search items', 'GET', '/Items?searchTerm=inception&Recursive=true&Limit=10&IncludeItemTypes=Movie,Series' + Q, 'items')
check('livetv info', 'GET', '/LiveTv/Info', 'obj')
for p in ('/LiveTv/Channels', '/LiveTv/Programs', '/LiveTv/Programs/Recommended', '/LiveTv/Recordings', '/LiveTv/Timers', '/LiveTv/SeriesTimers'):
    check('livetv ' + p, 'GET', p + '?userId=%s&Limit=10' % UID, 'items')
check('livetv programs POST', 'POST', '/LiveTv/Programs', 'items', body={'UserId': UID})
check('client log', 'POST', '/ClientLog/Document?name=t.log', 'none', ok_codes=(200, 204))

# ---- browse the real tree
first_items = []
for v in (views or {}).get('Items', [])[:12]:
    ctype = v.get('CollectionType'); vid = v['Id']
    r, c, _, _ = check('view children: ' + v.get('Name', '?'), 'GET', '/Items?ParentId=%s&Limit=40&StartIndex=0&SortBy=SortName&SortOrder=Ascending%s' % (vid, Q), 'items')
    check('view latest: ' + v.get('Name', '?'), 'GET', '/Items/Latest?ParentId=%s&Limit=16%s' % (vid, Q), 'list')
    check('view recursive movies: ' + v.get('Name', '?'), 'GET', '/Items?ParentId=%s&Recursive=true&IncludeItemTypes=Movie,Series&Limit=20&SortBy=DateCreated,SortName&SortOrder=Descending%s' % (vid, Q), 'items')
    check('view genres: ' + v.get('Name', '?'), 'GET', '/Genres?ParentId=%s&userId=%s&Limit=50' % (vid, UID), 'items')
    if r and r['Items']: first_items += r['Items'][:2]
# find a movie and a series
movie = series = None
for it in first_items:
    if it.get('Type') == 'Movie' and not movie: movie = it
    if it.get('Type') == 'Series' and not series: series = it
if not movie:
    r, *_ = check('find a movie', 'GET', '/Items?Recursive=true&IncludeItemTypes=Movie&Limit=5&SearchTerm=inception' + Q, 'items')
    if r and r['Items']: movie = r['Items'][0]
if not series:
    r, *_ = check('find a series', 'GET', '/Items?Recursive=true&IncludeItemTypes=Series&Limit=5&SearchTerm=breaking' + Q, 'items')
    if r and r['Items']: series = r['Items'][0]
print('movie:', movie and (movie['Name'], movie['Id']), ' series:', series and (series['Name'], series['Id']))
PROFILE = {'DeviceProfile': {'MaxStreamingBitrate': 120000000, 'DirectPlayProfiles': [{'Container': 'mp4,m4v,mkv,webm', 'Type': 'Video', 'VideoCodec': 'h264,hevc,vp9,av1', 'AudioCodec': 'aac,mp3,ac3,eac3,opus'}],
           'TranscodingProfiles': [{'Container': 'ts', 'Type': 'Video', 'AudioCodec': 'aac,mp3', 'VideoCodec': 'h264', 'Context': 'Streaming', 'Protocol': 'hls'}], 'SubtitleProfiles': [{'Format': 'vtt', 'Method': 'External'}, {'Format': 'srt', 'Method': 'External'}]}}
def item_checks(it, label):
    iid = it['Id']
    for n, p in (('item', '/Items/%s?userId=%s' % (iid, UID)), ('item (user path)', '/Users/%s/Items/%s' % (UID, iid))):
        r, *_ = check(label + ' ' + n, 'GET', p, 'obj', ['Id', 'Name', 'Type', 'ServerId'])
    check(label + ' ancestors', 'GET', '/Items/%s/Ancestors?userId=%s' % (iid, UID), 'list')
    check(label + ' similar', 'GET', '/Items/%s/Similar?userId=%s&Limit=12' % (iid, UID), 'items')
    check(label + ' intros', 'GET', '/Items/%s/Intros?userId=%s' % (iid, UID), 'items')
    check(label + ' intros (old path)', 'GET', '/Users/%s/Items/%s/Intros' % (UID, iid), 'items')
    check(label + ' local trailers', 'GET', '/Items/%s/LocalTrailers?userId=%s' % (iid, UID), 'list')
    check(label + ' special features', 'GET', '/Items/%s/SpecialFeatures?userId=%s' % (iid, UID), 'list')
    check(label + ' theme media', 'GET', '/Items/%s/ThemeMedia?userId=%s' % (iid, UID), 'obj', ['ThemeVideosResult', 'ThemeSongsResult'])
    check(label + ' image list', 'GET', '/Items/%s/Images' % iid, 'list')
    check(label + ' collections of item', 'GET', '/Items/%s/Collections?userId=%s' % (iid, UID), 'items')
    check(label + ' mark played', 'POST', '/UserPlayedItems/%s?userId=%s' % (iid, UID), 'none', ok_codes=(200, 204))
    check(label + ' unmark played', 'DELETE', '/UserPlayedItems/%s?userId=%s' % (iid, UID), 'none', ok_codes=(200, 204))
    check(label + ' favorite', 'POST', '/UserFavoriteItems/%s?userId=%s' % (iid, UID), 'none', ok_codes=(200, 204))
    check(label + ' unfavorite', 'DELETE', '/UserFavoriteItems/%s?userId=%s' % (iid, UID), 'none', ok_codes=(200, 204))
    for t in ('Primary', 'Backdrop', 'Logo', 'Thumb'):
        code, data, ct, dt, loc = call('GET', '/Items/%s/Images/%s?maxWidth=400&quality=90' % (iid, t), raw=True)
        ok = code in (200, 302, 301, 404)   # 404 = no such picture, which every client handles
        rows.append((label + ' image ' + t, code, round(dt, 2), [] if ok and dt < 6 else ['bad image answer %s' % code]))
        if not ok or dt >= 6: bad.append((label + ' image ' + t, 'GET images', ['HTTP %s %.1fs' % (code, dt)]))
if movie:
    item_checks(movie, 'MOVIE')
    pb, c, _, _ = check('MOVIE playbackinfo (POST + profile)', 'POST', '/Items/%s/PlaybackInfo?userId=%s&startTimeTicks=0&isPlayback=true&autoOpenLiveStream=true&maxStreamingBitrate=120000000' % (movie['Id'], UID), 'obj', ['MediaSources', 'PlaySessionId'], body=PROFILE, slow=25)
    pb2, *_ = check('MOVIE playbackinfo (GET)', 'GET', '/Items/%s/PlaybackInfo?userId=%s' % (movie['Id'], UID), 'obj', ['MediaSources'], slow=25)
    check('MOVIE additional parts', 'GET', '/Videos/%s/AdditionalParts?userId=%s' % (movie['Id'], UID), 'items')
    if pb and pb.get('MediaSources'):
        ms = pb['MediaSources'][0]
        print('MediaSource keys:', sorted(ms.keys()))
        for k in ('Id', 'Path', 'Protocol', 'Container', 'MediaStreams', 'SupportsDirectPlay', 'SupportsDirectStream', 'SupportsTranscoding', 'RunTimeTicks', 'Type'):
            if k not in ms: bad.append(('MOVIE mediasource', k, ['missing ' + k]))
        play = '/Videos/%s/stream?static=true&mediaSourceId=%s&PlaySessionId=%s&api_key=%s' % (movie['Id'], ms['Id'], pb.get('PlaySessionId'), TOKEN)
        if ms.get('TranscodingUrl') and not ms.get('SupportsDirectPlay'): play = ms['TranscodingUrl'] if ms['TranscodingUrl'].startswith('/') else '/' + ms['TranscodingUrl']
        print('playing via', play[:110])
        code, data, ct, dt, loc = call('GET', play, headers={'Range': 'bytes=0-1023'}, raw=True, timeout=60)
        print('first bytes:', code, ct, dt, 'location=', (loc or '')[:90])
        rows.append(('MOVIE first bytes', code, round(dt, 2), [] if code in (200, 206, 302, 301) else ['no video: HTTP %s %r' % (code, data[:80])]))
        if code not in (200, 206, 302, 301): bad.append(('MOVIE first bytes', play[:90], ['HTTP %s %r' % (code, data[:80])]))
        check('MOVIE progress start', 'POST', '/Sessions/Playing', 'none', body={'ItemId': movie['Id'], 'MediaSourceId': ms['Id'], 'PlaySessionId': pb.get('PlaySessionId'), 'PositionTicks': 0, 'CanSeek': True}, ok_codes=(200, 204))
        check('MOVIE progress', 'POST', '/Sessions/Playing/Progress', 'none', body={'ItemId': movie['Id'], 'MediaSourceId': ms['Id'], 'PositionTicks': 600000000, 'IsPaused': False}, ok_codes=(200, 204))
        check('MOVIE progress stop', 'POST', '/Sessions/Playing/Stopped', 'none', body={'ItemId': movie['Id'], 'MediaSourceId': ms['Id'], 'PositionTicks': 600000000}, ok_codes=(200, 204))
if series:
    item_checks(series, 'SERIES')
    se, *_ = check('SERIES seasons', 'GET', '/Shows/%s/Seasons?userId=%s&Fields=ItemCounts' % (series['Id'], UID), 'items', slow=10)
    ep, *_ = check('SERIES episodes', 'GET', '/Shows/%s/Episodes?userId=%s&Fields=Overview,MediaSources' % (series['Id'], UID), 'items', slow=15)
    if se and se['Items']:
        s0 = se['Items'][0]
        check('SEASON episodes (seasonId)', 'GET', '/Shows/%s/Episodes?userId=%s&seasonId=%s' % (series['Id'], UID, s0['Id']), 'items', slow=15)
        check('SEASON children', 'GET', '/Items?ParentId=%s&userId=%s' % (s0['Id'], UID), 'items', slow=15)
    if ep and ep['Items']:
        e0 = ep['Items'][0]
        check('EPISODE item', 'GET', '/Items/%s?userId=%s' % (e0['Id'], UID), 'obj', ['Id', 'Name', 'SeriesId'])
        pb, *_ = check('EPISODE playbackinfo', 'POST', '/Items/%s/PlaybackInfo?userId=%s' % (e0['Id'], UID), 'obj', ['MediaSources'], body=PROFILE, slow=25)

# ---- many clients open the home screen with ~15 parallel requests
def par(i):
    p = ['/UserViews?userId=%s' % UID, '/UserItems/Resume?Limit=12&MediaTypes=Video', '/Shows/NextUp?Limit=20', '/Items/Latest?Limit=16', '/Items/Filters2', '/Genres?Limit=10', '/System/Info/Public'][i % 7]
    return call('GET', p)
t = time.time()
with cf.ThreadPoolExecutor(20) as ex: res = list(ex.map(par, range(35)))
dt = time.time() - t
errs = [r for r in res if r[0] != 200]
rows.append(('35 parallel home requests', 200, round(dt, 2), [] if not errs and dt < 8 else ['%d failed, %.1fs' % (len(errs), dt)]))
if errs or dt >= 8: bad.append(('parallel', '35 requests', ['%d failed, %.1fs' % (len(errs), dt)]))

print('\n%-46s %5s %6s' % ('call', 'code', 'sec'))
for n, c, d, p in rows: print('%-46s %5s %6s  %s' % (n[:46], c, d, ('<-- ' + '; '.join(p)) if p else ''))
print('\n%d calls, %d with problems' % (len(rows), len(bad)))
for n, p, pr in bad: print(' -', n, '|', p[:100], '|', '; '.join(pr))
