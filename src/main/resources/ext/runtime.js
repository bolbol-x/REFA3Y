// CloudStreamPC runtime shim - evaluated in every extension's private QuickJS engine BEFORE the extension code.
// Bridges (provided by the JVM): __httpSync, __httpMulti, __htmlParse, __htmlQuery, __log, __sleep
(function (g) {
  'use strict';
  var registry = [];
  var WRAP = '\u0001json:';

  function hasHeader(h, name) {
    name = name.toLowerCase();
    for (var k in h) if (k.toLowerCase() === name) return true;
    return false;
  }
  function str(x) { return typeof x === 'string' ? x : (x === undefined ? 'undefined' : (typeof x === 'object' ? safeJson(x) : String(x))); }
  function safeJson(x) { try { return JSON.stringify(x); } catch (e) { return String(x); } }

  // ---------- logging ----------
  function log() {
    var parts = [];
    for (var i = 0; i < arguments.length; i++) parts.push(str(arguments[i]));
    __log(parts.join(' '));
  }
  g.console = { log: log, info: log, warn: log, error: log, debug: log };

  // ---------- http ----------
  function http(url, opts) {
    opts = opts || {};
    var headers = {};
    var src = opts.headers || {};
    for (var k in src) headers[k] = String(src[k]);
    var body = opts.body !== undefined ? opts.body : opts.data;
    if (opts.json !== undefined) {
      body = JSON.stringify(opts.json);
      if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/json';
    } else if (body !== undefined && body !== null && typeof body === 'object') {
      body = Object.keys(body).map(function (k) { return encodeURIComponent(k) + '=' + encodeURIComponent(body[k]); }).join('&');
      if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded';
    }
    var hasBody = body !== undefined && body !== null;
    var method = String(opts.method || (hasBody ? 'POST' : 'GET')).toUpperCase();
    var raw = __httpSync(String(url), JSON.stringify({
      method: method, headers: headers, body: hasBody ? String(body) : null,
      timeout: opts.timeout || 0, redirect: opts.followRedirects !== false
    }));
    var r = JSON.parse(raw);
    if (r.error) throw new Error('HTTP request failed: ' + r.error + ' (' + url + ')');
    var parsed, parsedDone = false;
    var res = {
      code: r.code, ok: r.code >= 200 && r.code < 300, headers: r.headers, body: r.body, url: r.url,
      text: function () { return r.body; }
    };
    Object.defineProperty(res, 'json', {
      enumerable: true,
      get: function () {
        if (!parsedDone) { parsedDone = true; try { parsed = JSON.parse(r.body); } catch (e) { parsed = undefined; } }
        return parsed;
      }
    });
    return res;
  }
  http.get = function (url, opts) { var o = Object.assign({}, opts || {}); o.method = 'GET'; return http(url, o); };
  http.post = function (url, opts) { var o = Object.assign({}, opts || {}); o.method = 'POST'; return http(url, o); };

  function getJson(url, opts) {
    var r = http(url, opts);
    var j = r.json;
    if (j === undefined) throw new Error('Expected JSON from ' + url + ' but got HTTP ' + r.code + ' (' + String(r.body).slice(0, 80).replace(/\s+/g, ' ') + ')');
    return j;
  }

  /** Fetch several JSON URLs in parallel. Returns an array (same order): parsed JSON, or null where a request failed. */
  function getJsonAll(urls, opts) {
    var o = JSON.stringify({ timeout: (opts && opts.timeout) || 0, headers: (opts && opts.headers) || {} });
    var rs = JSON.parse(__httpMulti(JSON.stringify(urls.map(String)), o));
    return rs.map(function (r) {
      if (!r || r.error || r.code < 200 || r.code > 299) return null;
      try { return JSON.parse(r.body); } catch (e) { return null; }
    });
  }

  // ---------- html (Jsoup-backed) ----------
  function parseHtml(html, baseUrl) {
    html = String(html == null ? '' : html);
    baseUrl = baseUrl || '';
    var id = __htmlParse(html, baseUrl);
    function q(mode, sel, attr) {
      var r = __htmlQuery(id, sel, mode, attr || '');
      if (r === '__expired__') { id = __htmlParse(html, baseUrl); r = __htmlQuery(id, sel, mode, attr || ''); }
      if (r.charAt(0) === '!') throw new Error('Bad CSS selector "' + sel + '": ' + r.slice(1));
      return JSON.parse(r);
    }
    function scoped(path, sel) {
      return String(sel).split(',').map(function (s) { return path + ' ' + s.trim(); }).join(', ');
    }
    function wrap(e) {
      if (!e) return e;
      Object.defineProperty(e, '_p', { value: e._p, enumerable: false });
      e.select = function (s) { return q('els', scoped(e._p, s)).map(wrap); };
      e.selectFirst = function (s) { return wrap(q('first', scoped(e._p, s))); };
      e.selectText = function (s) { return q('text', scoped(e._p, s)); };
      e.selectAttr = function (s, a) { return q('attr', scoped(e._p, s), a); };
      e.attr = function (n) { return e.attrs[n]; };
      return e;
    }
    return {
      html: html,
      select: function (s) { return q('els', s).map(wrap); },
      selectFirst: function (s) { return wrap(q('first', s)); },
      selectText: function (s) { return q('text', s); },
      selectAttr: function (s, a) { return q('attr', s, a); }
    };
  }

  function sleep(ms) { __sleep(String(Math.min(Math.max(0, ms | 0), 5000))); }

  // ---------- registry ----------
  var cloudstream = {
    version: '1.0',
    registerExtension: function (def) {
      if (!def || typeof def !== 'object') throw new Error('registerExtension(def) needs an object');
      registry.push(def);
      return def;
    },
    http: http, getJson: getJson, getJsonAll: getJsonAll, parseHtml: parseHtml, log: log, sleep: sleep
  };
  g.cloudstream = cloudstream;

  // ---------- tiny browser-ish polyfills extensions often assume ----------
  var timerId = 0;
  g.setTimeout = function (fn) {
    var args = Array.prototype.slice.call(arguments, 2);
    var id = ++timerId;
    Promise.resolve().then(function () { if (typeof fn === 'function') fn.apply(null, args); });
    return id;
  };
  g.clearTimeout = function () {};
  g.setInterval = function () { return 0; };
  g.clearInterval = function () {};
  var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  if (!g.btoa) g.btoa = function (s) {
    s = String(s); var out = '';
    for (var i = 0; i < s.length; i += 3) {
      var a = s.charCodeAt(i), b = s.charCodeAt(i + 1), c = s.charCodeAt(i + 2);
      out += B64[a >> 2] + B64[((a & 3) << 4) | (b >> 4 || 0)] +
        (isNaN(b) ? '=' : B64[((b & 15) << 2) | (c >> 6 || 0)]) + (isNaN(c) ? '=' : B64[c & 63]);
    }
    return out;
  };
  if (!g.atob) g.atob = function (s) {
    s = String(s).replace(/[^A-Za-z0-9+\/]/g, ''); var out = '', bits = 0, val = 0;
    for (var i = 0; i < s.length; i++) {
      val = (val << 6) | B64.indexOf(s[i]); bits += 6;
      if (bits >= 8) { bits -= 8; out += String.fromCharCode((val >> bits) & 255); }
    }
    return out;
  };

  // ---------- invoked by the JVM ----------
  g.__cs_meta = function () {
    var d = registry[0];
    if (!d) return 'null';
    return JSON.stringify({
      name: d.name, internalName: d.internalName, language: d.language, types: d.types, tvTypes: d.tvTypes,
      description: d.description,
      hasMain: typeof d.getMainPage === 'function' || d.mainPage !== undefined,
      hasSearch: typeof d.search === 'function', hasLoad: typeof d.load === 'function', hasLinks: typeof d.loadLinks === 'function'
    });
  };

  g.__cs_invoke = async function (method, argJson) {
    var d = registry[0];
    if (!d) throw new Error('The extension never called cloudstream.registerExtension({...})');
    var arg = argJson ? JSON.parse(argJson) : {};
    var res;
    if (method === 'main') {
      var mp = typeof d.getMainPage === 'function' ? d.getMainPage(arg.page || 1, arg.filter || 'all') : d.mainPage;
      if (typeof mp === 'function') mp = mp.call(d);
      res = await mp;
    } else if (method === 'search') {
      if (typeof d.search !== 'function') throw new Error('This extension has no search()');
      res = await d.search(arg.query, arg.page || 1, arg.filter || 'all');
    } else if (method === 'load') {
      if (typeof d.load !== 'function') throw new Error('This extension has no load()');
      res = await d.load(arg.url);
      var eps = res && (res.episodes || res.videos);
      if (Array.isArray(eps)) eps.forEach(function (e) {
        if (e && typeof e === 'object' && e.data !== undefined && typeof e.data !== 'string') e.data = WRAP + JSON.stringify(e.data);
      });
      if (res && typeof res === 'object' && res.data !== undefined && typeof res.data !== 'string') res.data = WRAP + JSON.stringify(res.data);
    } else if (method === 'links') {
      if (typeof d.loadLinks !== 'function') throw new Error('This extension has no loadLinks()');
      var data = arg.data;
      if (typeof data === 'string' && data.indexOf(WRAP) === 0) data = JSON.parse(data.slice(WRAP.length));
      res = await d.loadLinks(data);
    } else throw new Error('unknown method ' + method);
    return res === undefined ? 'null' : JSON.stringify(res);
  };
})(globalThis);
