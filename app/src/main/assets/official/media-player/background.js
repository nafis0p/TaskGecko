// Keeps the media links found in each tab (from page reports and network responses) and
// downloads files through the browser's download manager.

var MEDIA_URL = /\.(m3u8|mpd|mp4|m4v|webm|mkv|mov|ogv|ogg|oga|mp3|m4a|aac|opus|wav|flac|m3u)(?:$|[?#])/i;
var MEDIA_MIME = /^(video\/|audio\/|application\/(vnd\.apple\.mpegurl|x-mpegurl|dash\+xml|mpegurl))/i;

// tabId -> { url: { url, kind, mime, size, title, time, source, duration } }
var network = {};
// tabId -> { frameId: [item, ...] }
var page = {};

function mediaKind(type, mime, url) {
  var t = String(type || '').toLowerCase();
  var m = String(mime || '').toLowerCase();
  var u = String(url || '').toLowerCase();
  if (/mpegurl|m3u8|dash\+xml|\.mpd(?:$|[?#])|\.m3u8(?:$|[?#])/.test(m + ' ' + u)) return 'stream';
  if (t === 'audio' || /^audio\//.test(m) || /\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)(?:$|[?#])/.test(u)) return 'audio';
  return 'video';
}

function looksMedia(details, headers) {
  var mime = '';
  var size = 0;
  for (var i = 0; i < headers.length; i++) {
    var h = headers[i];
    if (!h || !h.name) continue;
    if (String(h.name).toLowerCase() === 'content-type') mime = String(h.value || '').split(';')[0].trim();
    if (String(h.name).toLowerCase() === 'content-length') size = parseInt(h.value, 10) || 0;
  }
  var url = String(details.url || '');
  if (!/^https?:/i.test(url)) return null;
  if (MEDIA_MIME.test(mime) || (details.type === 'media' && (MEDIA_URL.test(url) || !mime || mime === 'application/octet-stream')) || MEDIA_URL.test(url)) {
    return { mime: mime, size: size };
  }
  return null;
}

function pruneTab(tabId) {
  var map = network[tabId];
  if (!map) return;
  var keys = Object.keys(map);
  if (keys.length <= 80) return;
  keys.sort(function (a, b) { return (map[b].time || 0) - (map[a].time || 0); });
  for (var i = 80; i < keys.length; i++) delete map[keys[i]];
}

if (browser.webRequest && browser.webRequest.onHeadersReceived) {
  browser.webRequest.onHeadersReceived.addListener(
    function (details) {
      if (!details || details.tabId == null || details.tabId < 0) return;
      var info = looksMedia(details, details.responseHeaders || []);
      if (!info) return;
      var tabId = details.tabId;
      if (!network[tabId]) network[tabId] = {};
      var prev = network[tabId][details.url] || {};
      network[tabId][details.url] = {
        url: details.url,
        kind: mediaKind(details.type, info.mime, details.url),
        mime: info.mime || prev.mime || '',
        size: info.size || prev.size || 0,
        title: prev.title || '',
        duration: prev.duration || 0,
        time: Date.now(),
        source: 'network'
      };
      pruneTab(tabId);
    },
    { urls: ['<all_urls>'], types: ['media', 'xmlhttprequest', 'object', 'other', 'main_frame'] },
    ['responseHeaders']
  );
}

if (browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener(function (tabId) {
    delete network[tabId];
    delete page[tabId];
  });
}

if (browser.tabs && browser.tabs.onUpdated) {
  browser.tabs.onUpdated.addListener(function (tabId, change) {
    if (change && change.url) {
      delete network[tabId];
      delete page[tabId];
    }
  });
}

function cleanItem(raw) {
  if (!raw || typeof raw.url !== 'string') return null;
  var url = raw.url.trim();
  if (!url || url.length > 4096) return null;
  if (!/^(https?:|blob:|data:)/i.test(url)) return null;
  return {
    url: url,
    kind: raw.kind === 'audio' || raw.kind === 'stream' ? raw.kind : (raw.kind === 'link' ? 'link' : 'video'),
    title: String(raw.title || '').slice(0, 200),
    mime: String(raw.mime || '').slice(0, 80),
    size: Number(raw.size) > 0 ? Number(raw.size) : 0,
    duration: Number(raw.duration) > 0 ? Number(raw.duration) : 0,
    source: raw.source === 'network' ? 'network' : (raw.source === 'link' ? 'link' : 'page'),
    pageUrl: String(raw.pageUrl || '').slice(0, 2048)
  };
}

function mergeReport(tabId, frameId, items) {
  if (tabId == null || tabId < 0 || !Array.isArray(items)) return;
  if (!page[tabId]) page[tabId] = {};
  var list = [];
  for (var i = 0; i < items.length && list.length < 60; i++) {
    var it = cleanItem(items[i]);
    if (!it) continue;
    var dup = false;
    for (var j = 0; j < list.length; j++) {
      if (list[j].url === it.url) { dup = true; break; }
    }
    if (!dup) list.push(it);
  }
  page[tabId][String(frameId == null ? 0 : frameId)] = list;
}

function allItems(tabId) {
  var out = [];
  var seen = {};
  function add(raw, fallbackSource) {
    var it = cleanItem(raw);
    if (!it) return;
    if (!it.source && fallbackSource) it.source = fallbackSource;
    if (seen[it.url]) {
      var old = seen[it.url];
      // A page report has the real title and duration; the network one has mime and size.
      if (!old.mime && it.mime) old.mime = it.mime;
      if (!old.size && it.size) old.size = it.size;
      if (!old.title && it.title) old.title = it.title;
      if (!old.duration && it.duration) old.duration = it.duration;
      return;
    }
    seen[it.url] = it;
    out.push(it);
  }
  var frames = page[tabId] || {};
  var keys = Object.keys(frames);
  // Page media first, then extra links found in the page.
  for (var k = 0; k < keys.length; k++) {
    if (keys[k] === 'links') continue;
    var items = frames[keys[k]] || [];
    for (var i = 0; i < items.length; i++) add(items[i]);
  }
  var links = frames['links'] || [];
  for (var l = 0; l < links.length; l++) add(links[l]);
  var net = network[tabId] || {};
  var nkeys = Object.keys(net);
  nkeys.sort(function (a, b) { return (net[b].time || 0) - (net[a].time || 0); });
  for (var n = 0; n < nkeys.length; n++) add(net[nkeys[n]]);
  return out.slice(0, 120);
}

function scanTab(tabId) {
  return new Promise(function (resolve) {
    if (!browser.tabs || !browser.tabs.sendMessage) { resolve(null); return; }
    var done = false;
    var timer = setTimeout(function () {
      if (done) return;
      done = true;
      resolve(null);
    }, 800);
    try {
      var p = browser.tabs.sendMessage(tabId, { op: 'media_scan' });
      if (!p || !p.then) {
        clearTimeout(timer);
        done = true;
        resolve(null);
        return;
      }
      p.then(function (resp) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve(resp || null);
      }, function () {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve(null);
      });
    } catch (e) {
      clearTimeout(timer);
      done = true;
      resolve(null);
    }
  });
}

function sanitizeName(raw, url) {
  var name = String(raw || '').replace(/[\\/:*?"<>|\x00-\x1f]/g, ' ').replace(/\s+/g, ' ').trim();
  if (!name) {
    try {
      var u = new URL(url);
      name = decodeURIComponent((u.pathname.split('/').pop() || '').split('?')[0]);
    } catch (e) {}
  }
  name = String(name || '').replace(/[\\/:*?"<>|\x00-\x1f]/g, ' ').replace(/\s+/g, ' ').trim();
  if (!name) name = 'media';
  if (name.length > 110) {
    var dot = name.lastIndexOf('.');
    var ext = dot > 0 && name.length - dot <= 8 ? name.slice(dot) : '';
    name = name.slice(0, 100 - ext.length) + ext;
  }
  if (!/\.[a-z0-9]{2,6}$/i.test(name)) {
    var ext2 = '';
    try {
      var u2 = new URL(url);
      var m = /\.([a-z0-9]{2,6})$/i.exec(u2.pathname);
      if (m) ext2 = '.' + m[1].toLowerCase();
      else if (/mpegurl|m3u8/i.test(u2.pathname)) ext2 = '.m3u8';
    } catch (e) {}
    if (!ext2 && /\.m3u8(?:$|[?#])/i.test(url)) ext2 = '.m3u8';
    if (!ext2 && /\.mpd(?:$|[?#])/i.test(url)) ext2 = '.mpd';
    if (!ext2) ext2 = '.mp4';
    name += ext2;
  }
  return name;
}

async function downloadMedia(msg) {
  var url = String(msg && msg.url || '').trim();
  if (!url || !/^(https?:|data:)/i.test(url)) {
    return { ok: false, error: 'This link cannot be downloaded directly' };
  }
  if (!browser.downloads || !browser.downloads.download) {
    return { ok: false, error: 'Downloads are not available' };
  }
  var name = sanitizeName(msg.filename || msg.title || '', url);
  var headers = msg.headers && typeof msg.headers === 'object' ? msg.headers : {};
  if (!headers.Referer) {
    if (/fbcdn\.net|facebook\.com/i.test(url)) headers.Referer = 'https://www.facebook.com/';
    else if (/twimg\.com|twitter\.com|x\.com/i.test(url)) headers.Referer = 'https://twitter.com/';
    else if (/youtube\.com|googlevideo\.com|ytimg\.com/i.test(url)) headers.Referer = 'https://www.youtube.com/';
  }
  try {
    var opts = { url: url, filename: name, saveAs: false };
    if (Object.keys(headers).length) opts.headers = headers;
    var id = await browser.downloads.download(opts);
    return { ok: true, id: id };
  } catch (e) {
    try {
      var id2 = await browser.downloads.download({ url: url, filename: name, saveAs: false });
      return { ok: true, id: id2 };
    } catch (e2) {
      return { ok: false, error: String((e2 && e2.message) || (e && e.message) || e2 || 'Download failed') };
    }
  }
}

browser.runtime.onMessage.addListener(function (msg, sender) {
  if (!msg || !msg.op) return undefined;
  var senderTab = sender && sender.tab ? sender.tab.id : null;
  var senderFrame = sender && sender.frameId != null ? sender.frameId : 0;

  if (msg.op === 'media_report') {
    mergeReport(senderTab, senderFrame, msg.items);
    if (msg.links) mergeReport(senderTab, 'links', msg.links);
    return Promise.resolve({ ok: true });
  }
  if (msg.op === 'media_scan_result') {
    if (msg.items) mergeReport(senderTab, senderFrame, msg.items);
    if (msg.links) mergeReport(senderTab, 'links', msg.links);
    return Promise.resolve({ ok: true });
  }
  if (msg.op === 'media_list') {
    var tabId = msg.tabId != null ? msg.tabId : senderTab;
    var work = tabId != null ? scanTab(tabId) : Promise.resolve(null);
    return work.then(function (resp) {
      if (!resp && tabId != null && page[tabId]) {
        // A failed/timed-out scan must not leave the previous scan's links shown as current.
        delete page[tabId]['scan'];
        delete page[tabId]['links'];
      }
      if (resp && resp.items) mergeReport(tabId, 'scan', resp.items);
      if (resp && resp.links) mergeReport(tabId, 'links', resp.links);
      return { ok: true, items: tabId != null ? allItems(tabId) : [] };
    });
  }
  if (msg.op === 'download_media') {
    return downloadMedia(msg).then(function (r) {
      if (r.ok && senderTab != null && msg.url) {
        if (!network[senderTab]) network[senderTab] = {};
      }
      return r;
    });
  }
  if (msg.op && String(msg.op).indexOf('playlist_') === 0) {
    return handlePlaylist(msg);
  }
  return undefined;
});

// ---------------------------------------------------------------- local playlists
var PLAYLIST_KEY = 'baMediaPlaylists';

function cleanPlaylistItem(raw) {
  if (!raw || typeof raw.url !== 'string') return null;
  var url = raw.url.trim();
  if (!/^(https?:)/i.test(url) || url.length > 4096) return null;
  return {
    url: url,
    title: String(raw.title || '').slice(0, 160),
    pageUrl: String(raw.pageUrl || '').slice(0, 2048),
    time: Number(raw.time) > 0 ? Number(raw.time) : 0,
    added: Number(raw.added) || Date.now(),
  };
}

function readPlaylists() {
  return browser.storage.local.get(PLAYLIST_KEY).then(function (v) {
    var list = v && v[PLAYLIST_KEY];
    return Array.isArray(list) ? list : [];
  });
}

function writePlaylists(list) {
  var trimmed = list.slice(0, 30);
  var rec = {};
  rec[PLAYLIST_KEY] = trimmed;
  return browser.storage.local.set(rec).then(function () { return trimmed; });
}

function handlePlaylist(msg) {
  return readPlaylists().then(function (list) {
    var op = msg.op;
    if (op === 'playlist_list') return { ok: true, playlists: list };
    if (op === 'playlist_create') {
      var name = String(msg.name || '').trim().slice(0, 60);
      if (!name) return { ok: false, playlists: list };
      var createdId = 'pl-' + Date.now() + '-' + Math.floor(Math.random() * 100000);
      list.push({ id: createdId, name: name, items: [] });
      return writePlaylists(list).then(function (saved) {
        return { ok: true, playlists: saved, createdId: createdId };
      });
    }
    if (op === 'playlist_add') {
      var pl = list.filter(function (p) { return p.id === msg.playlistId; })[0];
      var item = cleanPlaylistItem(msg.item);
      if (!pl || !item) return { ok: false, playlists: list };
      if (!pl.items) pl.items = [];
      var exists = pl.items.some(function (x) { return x.url === item.url; });
      if (!exists) {
        pl.items.unshift(item);
        pl.items = pl.items.slice(0, 200);
        return writePlaylists(list).then(function (saved) {
          return { ok: true, playlists: saved, added: true };
        });
      }
      return { ok: true, playlists: list, added: false };
    }
    if (op === 'playlist_remove') {
      var target = list.filter(function (p) { return p.id === msg.playlistId; })[0];
      if (!target) return { ok: false, playlists: list };
      target.items = (target.items || []).filter(function (x) { return x.url !== msg.url; });
      return writePlaylists(list).then(function (saved) { return { ok: true, playlists: saved }; });
    }
    if (op === 'playlist_delete') {
      var next = list.filter(function (p) { return p.id !== msg.playlistId; });
      return writePlaylists(next).then(function (saved) { return { ok: true, playlists: saved }; });
    }
    return { ok: false, playlists: list };
  });
}
