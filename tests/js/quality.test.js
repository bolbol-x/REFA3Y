// Node tests for the playback-quality helpers in src/main/resources/web/js/player.js.
// Run: node --test tests/js/
// The helpers sit between the "quality helpers BEGIN/END" markers inside the player's IIFE,
// so they are loaded here by slicing that block out of the file and running it in a sandbox.
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const file = path.join(__dirname, '..', '..', 'src', 'main', 'resources', 'web', 'js', 'player.js');
const src = fs.readFileSync(file, 'utf8');
const begin = src.indexOf('// ---- quality helpers BEGIN');
const end = src.indexOf('// ---- quality helpers END');
assert.ok(begin > 0 && end > begin, 'quality helper markers missing in player.js');
const block = src.slice(begin, end);
const ctx = {};
vm.createContext(ctx);
vm.runInContext(block + '\n;this.api = { MAX_QUALITY, maxQualityPref, heightOf, orderByQuality, levelCapIndex };', ctx);
const { maxQualityPref, heightOf, orderByQuality, levelCapIndex } = ctx.api;

const fakeStore = (v) => ({ get: (k, d) => (v === undefined ? d : v) });
const names = (list) => list.map((l) => l.name);

test('stored choice: defaults to auto, accepts the four values, rejects junk', () => {
  assert.equal(maxQualityPref(fakeStore(undefined)), 'auto');
  for (const v of ['auto', '1080', '720', '480']) assert.equal(maxQualityPref(fakeStore(v)), v);
  assert.equal(maxQualityPref(fakeStore('4320')), 'auto');
  assert.equal(maxQualityPref(fakeStore('')), 'auto');
});

test('heightOf reads labels', () => {
  assert.equal(heightOf('1080p'), 1080);
  assert.equal(heightOf('Movie 720P WEB'), 720);
  assert.equal(heightOf('2160p HDR'), 2160);
  assert.equal(heightOf('480'), 480);
  assert.equal(heightOf('4K UHD'), 2160);
  assert.equal(heightOf('HD'), 720);
  assert.equal(heightOf('SD'), 480);
  assert.equal(heightOf('Server A'), 0);
  assert.equal(heightOf(undefined), 0);
});

test('auto keeps the extension order', () => {
  const list = [{ quality: '1080p', name: 'a' }, { quality: '480p', name: 'b' }, { quality: '720p', name: 'c' }];
  assert.deepEqual(names(orderByQuality(list, 'auto')), ['a', 'b', 'c']);
});

test('limit 720: sources at or under 720 come first, highest first; over-limit last', () => {
  const list = [{ quality: '1080p', name: 'a' }, { quality: '480p', name: 'b' }, { quality: '720p', name: 'c' }, { quality: '2160p', name: 'd' }];
  assert.deepEqual(names(orderByQuality(list, '720')), ['c', 'b', 'a', 'd']);
});

test('limit 480: only 480 and below are ahead; then the rest lowest first', () => {
  const list = [{ quality: '2160p', name: 'u' }, { quality: '1080p', name: 'a' }, { quality: '720p', name: 'c' }, { quality: '480p', name: 'b' }];
  assert.deepEqual(names(orderByQuality(list, '480')), ['b', 'c', 'a', 'u']);
});

test('sources with no height stay between the under-limit and over-limit ones, in their order', () => {
  const list = [{ quality: '1080p', name: 'over' }, { name: 'nolabel-1' }, { quality: '720p', name: 'under' }, { quality: 'Server', name: 'nolabel-2' }];
  assert.deepEqual(names(orderByQuality(list, '720')), ['under', 'nolabel-1', 'nolabel-2', 'over']);
});

test('the height may come from the name when the quality field is empty', () => {
  const list = [{ quality: '', name: 'Movie 1080p' }, { quality: '', name: 'Movie 480p' }];
  assert.deepEqual(names(orderByQuality(list, '480')), ['Movie 480p', 'Movie 1080p']);
});

test('nothing is dropped; empty input gives an empty list', () => {
  const list = [{ quality: '1080p', name: 'x' }, { quality: '1080p', name: 'y' }, { quality: '720p', name: 'z' }];
  assert.equal(orderByQuality(list, '720').length, 3);
  assert.equal(JSON.stringify(orderByQuality([], '720')), '[]');
  assert.equal(JSON.stringify(orderByQuality(undefined, '720')), '[]');
});

test('HLS cap: highest level at or under the limit', () => {
  const levels = [{ height: 1080 }, { height: 720 }, { height: 480 }, { height: 360 }];
  assert.equal(levelCapIndex(levels, '720'), 1);
  assert.equal(levelCapIndex(levels, '1080'), 0);
  assert.equal(levelCapIndex(levels, '480'), 2);
});

test('HLS cap: when every level is above the limit, use the lowest one', () => {
  assert.equal(levelCapIndex([{ height: 1080 }, { height: 720 }], '480'), 1);
});

test('HLS cap: no cap for auto, no levels, or levels without heights', () => {
  assert.equal(levelCapIndex([{ height: 1080 }], 'auto'), -1);
  assert.equal(levelCapIndex([], '720'), -1);
  assert.equal(levelCapIndex(undefined, '720'), -1);
  assert.equal(levelCapIndex([{}, { height: 0 }], '720'), -1);
});

test('HLS cap ignores levels without a height when others have one', () => {
  assert.equal(levelCapIndex([{}, { height: 1080 }, { height: 720 }], '720'), 2);
});
