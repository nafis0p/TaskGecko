// Everything about videos: the Ask AI button on videos and YouTube thumbnails, and reading the
// captions of a video. It runs before content.js in the same page and offers window.__videoInit,
// which content.js calls once with its connection to the app.
//
// Reading YouTube captions: the web player's caption links need a token that only the YouTube
// player can make, so the request is made the way the YouTube apps make it (Android VR, Android and
// iOS clients), which do not need it. The transcript request that the YouTube page itself uses and
// the page's own transcript panel are the fallbacks. When everything fails, the answer says which
// step failed.

window.__videoInit = function (env) {
  var port = env.port;
  var isTop = env.isTop;
  var clean = env.clean;

  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function isYouTube() {
    return /(^|\.)youtube(?:-nocookie)?\.com$|^youtu\.be$/.test(location.hostname);
  }

  // Videos can live in open or closed shadow trees (for example many custom players), so
  // document.querySelector('video') alone is not enough.
  function shadowRootOf(el) {
    if (!el) return null;
    try { return el.openOrClosedShadowRoot || el.shadowRoot || null; } catch (e) { return null; }
  }

  var videoScanTimedOut = false;
  function collectVideos(root, acc, depth, deadline) {
    if (!root || depth > 8 || acc.length >= 120) return;
    if (deadline && Date.now() >= deadline) {
      videoScanTimedOut = true;
      return;
    }
    try {
      var vids = root.querySelectorAll ? root.querySelectorAll('video') : [];
      for (var i = 0; i < vids.length && acc.length < 120; i++) {
        if (acc.indexOf(vids[i]) < 0) acc.push(vids[i]);
      }
      var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
      for (var j = 0; j < all.length && acc.length < 120; j++) {
        if (deadline && (j & 63) === 0 && Date.now() >= deadline) {
          videoScanTimedOut = true;
          return;
        }
        var sr = shadowRootOf(all[j]);
        if (sr) collectVideos(sr, acc, depth + 1, deadline);
        if (videoScanTimedOut) return;
      }
    } catch (e) {}
  }

  function allVideos() {
    var acc = [];
    collectVideos(document, acc, 0);
    return acc;
  }

  var lastShadowVideoCheck = 0;
  var lastShadowVideo = false;
  function hasVideoElement() {
    try { if (document.querySelector('video')) return true; } catch (e) {}
    var now = Date.now();
    if (now - lastShadowVideoCheck < 3000) return lastShadowVideo;
    lastShadowVideoCheck = now;
    videoScanTimedOut = false;
    var found = [];
    collectVideos(document, found, 0, now + 60);
    if (found.length) lastShadowVideo = true;
    else if (!videoScanTimedOut) lastShadowVideo = false;
    return lastShadowVideo;
  }

  // Tells the app whether the page shows a video (a watch page on YouTube, a video element elsewhere).
  var lastVideo = null;
  function reportVideo() {
    if (!isTop) return;
    var present = isYouTube()
      ? (location.pathname === '/watch' || location.pathname.indexOf('/shorts/') === 0)
      : hasVideoElement();
    if (present !== lastVideo) {
      lastVideo = present;
      port.postMessage({ type: 'video', present: present });
    }
  }

  // 1:23 or 1:02:03 or 12.5 -> whole seconds
  function secs(ts) {
    var p = String(ts).replace(',', '.').split(':');
    var n = 0;
    for (var i = 0; i < p.length; i++) n = n * 60 + (parseFloat(p[i]) || 0);
    return Math.round(n);
  }

  // The first {...} after a marker in a text, found by counting braces (strings are respected).
  function jsonAfter(text, marker) {
    var at = text.indexOf(marker);
    if (at < 0) return null;
    var start = text.indexOf('{', at + marker.length);
    if (start < 0) return null;
    var depth = 0;
    var inStr = false;
    var esc = false;
    for (var i = start; i < text.length; i++) {
      var c = text.charAt(i);
      if (inStr) {
        if (esc) esc = false;
        else if (c === '\\') esc = true;
        else if (c === '"') inStr = false;
      } else if (c === '"') {
        inStr = true;
      } else if (c === '{') {
        depth++;
      } else if (c === '}') {
        depth--;
        if (depth === 0) {
          try { return JSON.parse(text.slice(start, i + 1)); } catch (e) { return null; }
        }
      }
    }
    return null;
  }

  // The value of the first property with this name, anywhere in a nested object.
  function findKey(obj, key, depth) {
    if (!obj || typeof obj !== 'object' || depth > 16) return null;
    if (Object.prototype.hasOwnProperty.call(obj, key)) return obj[key];
    for (var k in obj) {
      var r = findKey(obj[k], key, depth + 1);
      if (r) return r;
    }
    return null;
  }

  // WebVTT or SRT text -> [[seconds, text], ...]. Accepts blank-line separated blocks as well as
  // tightly packed cues, skips WEBVTT/NOTE/STYLE headers and SRT cue numbers, and strips
  // inline markup such as <c> or Twitter's <X-word-ms> word tags.
  function parseVtt(text) {
    var out = [];
    var lines = String(text || '').replace(/^\uFEFF/, '').replace(/\r/g, '').split('\n');
    var cur = null;
    var header = false;
    function flush() {
      if (cur && cur.text) out.push([cur.t, decodeEntities(cur.text)]);
      cur = null;
    }
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i].trim();
      if (!line) { flush(); header = false; continue; }
      if (i === 0 && /^WEBVTT\b/.test(line)) continue;
      if (/^(NOTE|STYLE|REGION)\b/.test(line)) { flush(); header = true; continue; }
      if (header) continue;
      var m = /((?:\d+:)?\d+:\d+(?:[.,]\d+)?)\s*-->/.exec(line);
      if (m) {
        flush();
        cur = { t: secs(m[1]), text: '' };
        continue;
      }
      if (cur) {
        if (/^(align|position|line|size|vertical):/.test(line)) continue;
        var s = line.replace(/<[^>]+>/g, '').replace(/\{\\[^}]+\}/g, '').replace(/\s+/g, ' ').trim();
        if (s) cur.text = cur.text ? cur.text + ' ' + s : s;
      } else if (/^\d+$/.test(line)) {
        // SRT cue number on its own line.
        continue;
      }
    }
    flush();
    return out;
  }

  // The video id of an address that points to a YouTube video (watch, shorts, embed, youtu.be).
  function ytIdFromUrl(href) {
    try {
      var u = new URL(href, location.href);
      if (u.hostname.replace(/^www\./, '') === 'youtu.be') return u.pathname.slice(1).split('/')[0] || null;
      if (/(^|\.)youtube\.com$|(^|\.)youtube-nocookie\.com$/.test(u.hostname)) {
        if (u.pathname === '/watch') return u.searchParams.get('v');
        var m = /^\/(shorts|embed|live|v)\/([\w-]{6,})/.exec(u.pathname);
        if (m) return m[2];
      }
    } catch (e) {}
    return null;
  }

  function decodeEntities(s) {
    try {
      var ta = document.createElement('textarea');
      ta.innerHTML = s;
      if (typeof ta.value === 'string') return ta.value;
    } catch (e) {}
    return String(s || '').replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>');
  }

  // A request made by the add-on itself, which may reach other sites.
  async function bg(msg) {
    try { return await browser.runtime.sendMessage(msg); } catch (e) { return null; }
  }

  function parseJson3(txt) {
    var out = [];
    try {
      var data = JSON.parse(txt);
      (data.events || []).forEach(function (ev) {
        if (!ev.segs) return;
        var s = ev.segs.map(function (x) { return x.utf8 || ''; }).join('').replace(/\s+/g, ' ').trim();
        if (s) out.push([Math.round((ev.tStartMs || 0) / 1000), s]);
      });
    } catch (e) {}
    return out;
  }

  // The older caption formats of YouTube: <text start="1.2" dur="3"> or <p t="1200" d="3000">
  function parseTimedXml(txt) {
    var out = [];
    try {
      var doc = new DOMParser().parseFromString(txt, 'text/xml');
      var texts = doc.getElementsByTagName('text');
      for (var i = 0; i < texts.length; i++) {
        var s = decodeEntities(String(texts[i].textContent || '')).replace(/\s+/g, ' ').trim();
        if (s) out.push([Math.round(parseFloat(texts[i].getAttribute('start')) || 0), s]);
      }
      if (out.length) return out;
      var ps = doc.getElementsByTagName('p');
      for (var j = 0; j < ps.length; j++) {
        var s2 = decodeEntities(String(ps[j].textContent || '')).replace(/\s+/g, ' ').trim();
        if (s2) out.push([Math.round((parseFloat(ps[j].getAttribute('t')) || 0) / 1000), s2]);
      }
    } catch (e) {}
    return out;
  }

  // Caption tracks ranked: written in the page's language, any written one, automatic in that
  // language, then anything else. Returning several lets us try the next one if the first fails.
  function pickTracks(tracks, lang) {
    var ranked = [];
    for (var i = 0; i < (tracks || []).length; i++) {
      var tr = tracks[i];
      if (!tr || !tr.baseUrl) continue;
      var manual = tr.kind !== 'asr';
      var same = String(tr.languageCode || '').slice(0, 2).toLowerCase() === lang;
      var score = (manual ? 20 : 0) + (same ? 10 : 0) + (tr.kind === 'asr' ? 0 : 1);
      ranked.push({ score: score, track: tr });
    }
    ranked.sort(function (a, b) { return b.score - a.score; });
    return ranked.slice(0, 4).map(function (x) { return x.track; });
  }

  function pickTrack(tracks, lang) {
    return pickTracks(tracks, lang)[0] || null;
  }

  async function readTrack(track) {
    var base = String(track.baseUrl || '');
    if (!base) return [];
    var plain = base.replace(/&fmt=[^&]*/, '');
    var sep = plain.indexOf('?') >= 0 ? '&' : '?';
    var formats = ['fmt=json3', 'fmt=srv3', 'fmt=vtt', ''];
    for (var i = 0; i < formats.length; i++) {
      var url = formats[i] ? plain + sep + formats[i] : plain;
      var r = await bg({ op: 'fetch', url: url, as: 'text', max: 6000000, credentials: 'omit' });
      if (!r || !r.ok || !r.text) continue;
      var segs;
      if (formats[i] === 'fmt=json3') segs = parseJson3(r.text);
      else if (formats[i] === 'fmt=vtt') segs = parseVtt(r.text);
      else segs = parseTimedXml(r.text).concat(parseVtt(r.text));
      if (segs.length) {
        segs.sort(function (a, b) { return a[0] - b[0]; });
        return segs;
      }
    }
    return [];
  }

  // The answer of the transcript request that the YouTube page itself makes.
  function parseTranscriptPanel(resp) {
    var list = findKey(resp, 'initialSegments', 0);
    var out = [];
    if (!list) return out;
    for (var i = 0; i < list.length; i++) {
      var r = list[i].transcriptSegmentRenderer;
      if (!r) continue;
      var runs = (r.snippet && r.snippet.runs) || [];
      var s = runs.map(function (x) { return x.text || ''; }).join('').replace(/\s+/g, ' ').trim();
      if (s) out.push([Math.round((parseInt(r.startMs, 10) || 0) / 1000), s]);
    }
    return out;
  }

  // Finds elements inside open or closed shadow roots (YouTube's modern player uses them).
  function deepFindAll(sel, limit, startRoot) {
    var max = limit || 200;
    var out = [];
    var start = Date.now();
    function walk(root, depth) {
      if (!root || depth > 7 || out.length >= max || Date.now() - start > 120) return;
      try {
        var found = root.querySelectorAll ? root.querySelectorAll(sel) : [];
        for (var i = 0; i < found.length && out.length < max; i++) {
          if (out.indexOf(found[i]) < 0) out.push(found[i]);
        }
        var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (var j = 0; j < all.length && out.length < max; j++) {
          if ((j & 63) === 0 && Date.now() - start > 120) return;
          var sr = shadowRootOf(all[j]);
          if (sr) walk(sr, depth + 1);
        }
      } catch (e) {}
    }
    walk(startRoot || document, 0);
    return out;
  }

  function deepFindOne(sel, startRoot) {
    return deepFindAll(sel, 1, startRoot)[0] || null;
  }

  function findWithin(root, sel) {
    if (!root) return null;
    try {
      var direct = root.querySelector ? root.querySelector(sel) : null;
      if (direct) return direct;
    } catch (e) {}
    return deepFindOne(sel, root);
  }

  // The transcript panel of YouTube, opened by the script when it is not open yet. Only for the
  // video that is open in this page. Handles both the legacy Polymer rows and the newer
  // <transcript-segment-view-model> rows inside shadow roots.
  async function ytDomTranscript() {
    var ROW_SEL = 'ytd-transcript-segment-renderer, transcript-segment-view-model';
    var rows = deepFindAll(ROW_SEL, 400);
    if (!rows.length) {
      var findBtn = function () {
        var list = deepFindAll(
          'ytd-video-description-transcript-section-renderer button, ytd-engagement-panel-section-list-renderer button, button[aria-label*="ranscript"], [aria-label*="ranscript"]',
          20,
        );
        return list[0] || null;
      };
      var btn = findBtn();
      if (!btn) {
        var more = deepFindOne('#description-inline-expander #expand, #expand');
        if (more) more.click();
        await sleep(500);
        btn = findBtn();
      }
      if (btn) btn.click();
      for (var i = 0; i < 24 && !deepFindAll(ROW_SEL, 1).length; i++) await sleep(250);
      rows = deepFindAll(ROW_SEL, 400);
    }
    var out = [];
    for (var j = 0; j < rows.length; j++) {
      var ts = findWithin(rows[j], '.segment-timestamp, .ytwTranscriptSegmentViewModelTimestamp, [class*="Timestamp"]');
      var tx = findWithin(rows[j], '.segment-text, span[role="text"], [class*="TranscriptSegmentViewModelText"]');
      if (!ts || !tx) continue;
      var s = tx.textContent.replace(/\s+/g, ' ').trim();
      if (s) out.push([secs(ts.textContent.trim()), s]);
    }
    return out;
  }

  // The clients that the YouTube apps use. They are asked one after the other.
  var CLIENTS = [
    {
      name: 'Android VR',
      num: '28',
      version: '1.60.19',
      ua: 'com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip',
      ctx: { clientName: 'ANDROID_VR', clientVersion: '1.60.19', deviceMake: 'Oculus', deviceModel: 'Quest 3', androidSdkVersion: 32, osName: 'Android', osVersion: '12L', hl: 'en', gl: 'US' }
    },
    {
      name: 'Android',
      num: '3',
      version: '20.10.38',
      ua: 'com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip',
      ctx: { clientName: 'ANDROID', clientVersion: '20.10.38', androidSdkVersion: 30, osName: 'Android', osVersion: '11', hl: 'en', gl: 'US' }
    },
    {
      name: 'iOS',
      num: '5',
      version: '20.10.4',
      ua: 'com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)',
      ctx: { clientName: 'IOS', clientVersion: '20.10.4', deviceMake: 'Apple', deviceModel: 'iPhone16,2', osName: 'iPhone', osVersion: '18.3.2.22D82', hl: 'en', gl: 'US' }
    }
  ];

  // The captions of a YouTube video, by its id (the page does not have to be open).
  async function ytTranscript(vid) {
    var lang = (document.documentElement.lang || navigator.language || 'en').slice(0, 2).toLowerCase();
    var diag = [];
    var title = '';
    var desc = '';
    var duration = 0;

    function note(details) {
      if (!details) return;
      if (!title) title = details.title || '';
      if (!desc) desc = details.shortDescription || '';
      if (!duration) duration = parseInt(details.lengthSeconds, 10) || 0;
    }
    function done(segs, source, track) {
      return {
        ok: true,
        source: source,
        title: title || document.title,
        lang: (track && track.languageCode) || '',
        auto: !!(track && track.kind === 'asr'),
        duration: duration,
        segs: segs
      };
    }

    // 1) The watch page: title, description and the data for the transcript request.
    var page = await bg({ op: 'fetch', url: 'https://www.youtube.com/watch?v=' + encodeURIComponent(vid) + '&hl=en', as: 'text', max: 9000000 });
    var html = page && page.ok ? page.text : '';
    diag.push('page ' + (page && page.ok ? 'ok' : ((page && page.error) || 'no answer')));
    var web = html ? jsonAfter(html, 'ytInitialPlayerResponse') : null;
    if (web) note(web.videoDetails);
    var keyMatch = /"INNERTUBE_API_KEY":"([^"]+)"/.exec(html);
    var apiKey = keyMatch ? keyMatch[1] : 'AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w';
    var verMatch = /"INNERTUBE_CLIENT_VERSION":"([^"]+)"/.exec(html);
    var webVersion = verMatch ? verMatch[1] : '2.20260101.00.00';

    // 2) The app clients: caption links that need no token.
    for (var c = 0; c < CLIENTS.length; c++) {
      var cl = CLIENTS[c];
      var resp = await bg({
        op: 'fetch',
        url: 'https://www.youtube.com/youtubei/v1/player?key=' + encodeURIComponent(apiKey) + '&prettyPrint=false',
        as: 'text',
        method: 'POST',
        credentials: 'omit',
        headers: {
          'Content-Type': 'application/json',
          'User-Agent': cl.ua,
          'X-YouTube-Client-Name': cl.num,
          'X-YouTube-Client-Version': cl.version
        },
        body: JSON.stringify({ context: { client: cl.ctx }, videoId: vid, contentCheckOk: true, racyCheckOk: true }),
        max: 4000000
      });
      if (!resp || !resp.ok) {
        diag.push(cl.name + ' ' + ((resp && resp.error) || 'no answer'));
        continue;
      }
      var pr = null;
      try { pr = JSON.parse(resp.text); } catch (e) {}
      if (!pr) {
        diag.push(cl.name + ' bad answer');
        continue;
      }
      note(pr.videoDetails);
      var tracks = [];
      try { tracks = pr.captions.playerCaptionsTracklistRenderer.captionTracks || []; } catch (e) {}
      var st = pr.playabilityStatus || {};
      if (!tracks.length) {
        diag.push(cl.name + ' ' + (st.status || '?') + (st.reason ? ' (' + String(st.reason).slice(0, 60) + ')' : '') + ', no captions listed');
        continue;
      }
      var picks = pickTracks(tracks, lang);
      var segs = [];
      var pick = null;
      for (var t = 0; t < picks.length && !segs.length; t++) {
        segs = await readTrack(picks[t]);
        if (segs.length) pick = picks[t];
      }
      if (segs.length) return done(segs, 'YouTube captions (' + cl.name + ' app route)', pick);
      diag.push(cl.name + ' caption file empty');
    }

    // 3) The transcript request that the YouTube page makes for its own transcript panel.
    try {
      var data = html ? jsonAfter(html, 'ytInitialData') : null;
      var ep = data ? findKey(data, 'getTranscriptEndpoint', 0) : null;
      if (ep && ep.params) {
        var tr = await bg({
          op: 'fetch',
          url: 'https://www.youtube.com/youtubei/v1/get_transcript?key=' + encodeURIComponent(apiKey) + '&prettyPrint=false',
          as: 'text',
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ context: { client: { clientName: 'WEB', clientVersion: webVersion, hl: 'en', gl: 'US' } }, params: ep.params }),
          max: 6000000
        });
        if (tr && tr.ok) {
          var panel = parseTranscriptPanel(JSON.parse(tr.text));
          if (panel.length) return done(panel, 'YouTube transcript', null);
          diag.push('transcript request empty');
        } else {
          diag.push('transcript request ' + ((tr && tr.error) || 'no answer'));
        }
      } else {
        diag.push('no transcript on the page');
      }
    } catch (e) {
      diag.push('transcript request failed');
    }

    // 4) The caption list of the web player (usually needs a token now).
    try {
      var wtracks = web.captions.playerCaptionsTracklistRenderer.captionTracks || [];
      var wpicks = pickTracks(wtracks, lang);
      for (var wi = 0; wi < wpicks.length; wi++) {
        var wp = wpicks[wi];
        if (String(wp.baseUrl).indexOf('exp=xpe') >= 0) continue;
        var wsegs = await readTrack(wp);
        if (wsegs.length) return done(wsegs, 'YouTube captions (web)', wp);
      }
    } catch (e) {}

    // 5) The transcript panel of the page, when this is the video that is open.
    if (isYouTube() && ytIdFromUrl(location.href) === vid) {
      var dom = await ytDomTranscript();
      if (dom && dom.length) return done(dom, 'YouTube transcript panel', null);
      diag.push('transcript panel empty');
    }
    return {
      ok: false,
      title: title,
      msg: 'No captions could be read for this video (' + diag.join('; ') + ').',
      fallback: (title + '\n' + desc).trim().slice(0, 2500)
    };
  }

  function siteOf() {
    var h = String(location.hostname || '').toLowerCase();
    if (h === 'facebook.com' || h.endsWith('.facebook.com') || h === 'fb.watch') return 'facebook';
    if (h === 'twitter.com' || h.endsWith('.twitter.com') || h === 'x.com' || h.endsWith('.x.com')) return 'twitter';
    return '';
  }

  function unescapeUrl(raw) {
    return String(raw || '')
      .replace(/\\u0026/gi, '&')
      .replace(/\\u0025/gi, '%')
      .replace(/\\\//g, '/')
      .replace(/&amp;/g, '&')
      .trim();
  }

  function scriptTexts() {
    var nodes = document.querySelectorAll ? document.querySelectorAll('script') : [];
    var out = [];
    for (var i = 0; i < nodes.length; i++) {
      var t = nodes[i].textContent || '';
      if (t) out.push(t);
    }
    return out;
  }

  function looksCaptionUrl(u) {
    return /^https?:\/\//i.test(u) &&
      (/\.(?:vtt|srt)(?:$|[?#])/i.test(u) || /\/subtitles?\//i.test(u));
  }

  // Facebook embeds caption tracks (video_available_captions_locales / captions_url) in JSON;
  // Twitter/X points to video.twimg.com/subtitles/.../*.vtt files. Both are also visible in
  // network requests captured by the background script.
  function collectSiteCaptionUrls(site, lang) {
    var out = [];
    function add(raw, l, auto, priority) {
      var u = unescapeUrl(raw);
      if (!looksCaptionUrl(u)) return;
      for (var i = 0; i < out.length; i++) if (out[i].url === u) return;
      var same = String(l || '').slice(0, 2).toLowerCase() === lang;
      out.push({ url: u, lang: l || '', auto: !!auto, priority: priority + (same ? 12 : 0) });
    }
    function walk(o) {
      if (!o || typeof o !== 'object' || depthGuard++ > 40000) return;
      if (Array.isArray(o)) {
        for (var a = 0; a < o.length && a < 60; a++) walk(o[a]);
        return;
      }
      var tracks = o.video_available_captions_locales || o.captionTracks || o.captions;
      if (Array.isArray(tracks)) {
        for (var i = 0; i < tracks.length && i < 30; i++) {
          var tr = tracks[i];
          if (!tr || typeof tr !== 'object') continue;
          var l = tr.locale || tr.localized_language || tr.language || tr.languageCode || '';
          var auto = !!tr.localized_creation_method || tr.kind === 'asr' || tr.auto_generated;
          add(tr.captions_url || tr.url || tr.baseUrl, l, auto, auto ? 2 : 5);
        }
      }
      add(o.captions_url || o.caption_url || o.subtitle_url || o.vtt_url, '', false, 4);
      for (var k in o) {
        if (k === 'captions_url' || k === 'caption_url' || k === 'subtitle_url' ||
            k === 'video_available_captions_locales' || k === 'captionTracks' || k === 'captions') continue;
        walk(o[k]);
      }
    }
    var depthGuard = 0;

    // Parsed JSON script blobs (Facebook watch/reel pages).
    var jsonScripts = document.querySelectorAll
      ? document.querySelectorAll('script[type="application/json"]') : [];
    for (var j = 0; j < jsonScripts.length; j++) {
      try {
        var text = jsonScripts[j].textContent || '';
        if (text.indexOf('caption') >= 0 || text.indexOf('subtitle') >= 0) walk(JSON.parse(text));
      } catch (e) {}
    }

    // Quoted URLs in ordinary scripts (Facebook escapes slashes and ampersands).
    var texts = scriptTexts();
    var keyRe = /"(?:captions_url|caption_url|subtitle_url|vtt_url)"\s*:\s*"([^"]+)"/gi;
    var urlRe = /https?:\/\/[^"'\s<>\\]+?\.(?:vtt|srt)(?:\?[^"'\s<>\\]*)?/gi;
    for (var s = 0; s < texts.length && out.length < 16; s++) {
      var norm = texts[s].replace(/\\u0026/gi, '&').replace(/\\u0025/gi, '%').replace(/\\\//g, '/');
      var m;
      var guard = 0;
      while ((m = keyRe.exec(norm)) && guard < 12 && out.length < 16) { guard++; add(m[1], '', false, 4); }
      keyRe.lastIndex = 0;
      while ((m = urlRe.exec(norm)) && guard < 24 && out.length < 16) {
        guard++;
        add(m[0], '', false, site === 'twitter' ? 6 : 3);
      }
      urlRe.lastIndex = 0;
    }
    out.sort(function (a, b) { return b.priority - a.priority; });
    return out;
  }

  // Twitter/X exposes subtitle tracks in its HLS master playlist plus per-track VTT playlists,
  // even before the viewer turns on CC.
  async function hlsCaptionUrls() {
    var out = [];
    var masters = [];
    try {
      var entries = performance.getEntriesByType ? performance.getEntriesByType('resource') : [];
      for (var i = 0; i < entries.length && masters.length < 4; i++) {
        var n = String(entries[i].name || '');
        if (/\.m3u8(?:$|[?#])/i.test(n) && /twimg\.com/i.test(n) && masters.indexOf(n) < 0) masters.push(n);
      }
    } catch (e) {}
    var texts = scriptTexts();
    var re = /https?:\/\/video\.twimg\.com\/[^"'\s<>\\]+?\.m3u8(?:\?[^"'\s<>\\]*)?/gi;
    for (var s = 0; s < texts.length && masters.length < 4; s++) {
      var norm = texts[s].replace(/\\u0026/gi, '&').replace(/\\\//g, '/');
      var m;
      while ((m = re.exec(norm)) && masters.length < 4) {
        var u = unescapeUrl(m[0]);
        if (/\/pl\//.test(u) && masters.indexOf(u) < 0) masters.push(u);
        else if (/\/amplify_video\//.test(u) && masters.indexOf(u) < 0) masters.push(u);
      }
    }
    for (var k = 0; k < masters.length && out.length < 6; k++) {
      var master = await bg({ op: 'fetch', url: masters[k], as: 'text', max: 400000 });
      if (!master || !master.ok || !master.text) continue;
      var lines = master.text.replace(/\r/g, '').split('\n');
      for (var li = 0; li < lines.length && out.length < 6; li++) {
        if (!/^#EXT-X-MEDIA:/i.test(lines[li]) || !/TYPE=SUBTITLES/i.test(lines[li])) continue;
        var um = /URI="([^"]+)"/.exec(lines[li]);
        var lm = /LANGUAGE="([^"]+)"/.exec(lines[li]);
        if (!um) continue;
        try {
          var trackUrl = new URL(unescapeUrl(um[1]), masters[k]).href;
          var pl = await bg({ op: 'fetch', url: trackUrl, as: 'text', max: 400000 });
          if (!pl || !pl.ok || !pl.text) continue;
          var plLines = pl.text.replace(/\r/g, '').split('\n');
          for (var p = 0; p < plLines.length && out.length < 6; p++) {
            var seg = plLines[p].trim();
            if (!seg || seg.charAt(0) === '#') continue;
            var vtt = new URL(seg, trackUrl).href;
            if (looksCaptionUrl(vtt) && out.indexOf(vtt) < 0) {
              out.push({ url: vtt, lang: lm ? lm[1] : '', auto: /auto-generated/i.test(lines[li]), priority: 8 });
              break;
            }
          }
        } catch (e) {}
      }
    }
    return out;
  }

  // A normal video element: caption files (<track>, site JSON, network requests, HLS) or the
  // cues of its text tracks. Works for Facebook and Twitter/X custom players too.
  async function htmlTranscript(v) {
    var site = siteOf();
    if (!v && !site) return null;
    var lang = (document.documentElement.lang || navigator.language || 'en').slice(0, 2).toLowerCase();
    var isCap = function (k) { return !k || k === 'subtitles' || k === 'captions'; };
    var candidates = [];
    function addCand(url, l, auto, priority) {
      var u = unescapeUrl(url);
      if (!/^(https?:|blob:)/i.test(u)) return;
      if (!/^blob:/i.test(u) && !looksCaptionUrl(u) && !/\.srt(?:$|[?#])/i.test(u)) return;
      for (var i = 0; i < candidates.length; i++) if (candidates[i].url === u) return;
      var same = String(l || '').slice(0, 2).toLowerCase() === lang;
      candidates.push({ url: u, lang: l || '', auto: !!auto, priority: priority + (same ? 12 : 0) });
    }
    var trackNodes = v && v.querySelectorAll && v.querySelectorAll('track[src]').length
      ? v.querySelectorAll('track[src]')
      : (document.querySelectorAll ? document.querySelectorAll('track[src]') : []);
    var els = Array.prototype.slice.call(trackNodes).filter(function (t) { return isCap(t.kind); });
    for (var i = 0; i < els.length; i++) addCand(els[i].src, els[i].srclang, false, 10);

    if (site) {
      var siteUrls = collectSiteCaptionUrls(site, lang);
      for (var c = 0; c < siteUrls.length; c++) {
        addCand(siteUrls[c].url, siteUrls[c].lang, siteUrls[c].auto, siteUrls[c].priority);
      }
      if (site === 'twitter') {
        var hlsUrls = await hlsCaptionUrls();
        for (var h = 0; h < hlsUrls.length; h++) {
          addCand(hlsUrls[h].url, hlsUrls[h].lang, hlsUrls[h].auto, hlsUrls[h].priority);
        }
      }
    }
    var net = await bg({ op: 'get_captions' });
    var netUrls = (net && net.urls) || [];
    for (var n = 0; n < netUrls.length; n++) addCand(netUrls[n], '', false, 7);

    candidates.sort(function (a, b) { return b.priority - a.priority; });
    var sourceName = site === 'facebook' ? 'Facebook captions'
      : (site === 'twitter' ? 'X / Twitter captions' : 'video captions');
    for (var f = 0; f < candidates.length && f < 8; f++) {
      var cand = candidates[f];
      var text = '';
      if (/^blob:/i.test(cand.url)) {
        try {
          var br = await fetch(cand.url);
          if (br.ok) text = await br.text();
        } catch (e) {}
      } else {
        var r = await bg({ op: 'fetch', url: cand.url, as: 'text', max: 3000000 });
        if (r && r.ok) text = r.text;
      }
      if (!text) continue;
      var segs = parseVtt(text);
      if (!segs.length) segs = parseJson3(text).concat(parseTimedXml(text));
      if (segs.length) {
        segs.sort(function (a, b) { return a[0] - b[0]; });
        return {
          ok: true, source: sourceName, title: document.title,
          lang: cand.lang, auto: cand.auto,
          duration: v ? (Math.round(v.duration || 0) || 0) : 0,
          segs: segs,
        };
      }
    }

    if (!v) return null;
    var tts = Array.prototype.slice.call(v.textTracks || []).filter(function (t) { return isCap(t.kind); });
    for (var k = 0; k < tts.length; k++) {
      var tt = tts[k];
      var was = tt.mode;
      if (was === 'disabled') tt.mode = 'hidden';
      // Cues may still be loading from the network; wait for them instead of checking once.
      for (var w = 0; w < 12 && (!tt.cues || !tt.cues.length); w++) await sleep(150);
      var out = [];
      var cues = tt.cues || [];
      for (var q = 0; q < cues.length; q++) {
        var s = String(cues[q].text || '').replace(/<[^>]+>/g, '').replace(/\s+/g, ' ').trim();
        if (s) out.push([Math.round(cues[q].startTime), s]);
      }
      if (was === 'disabled') tt.mode = was;
      if (out.length) {
        return { ok: true, source: 'video text track', title: document.title, lang: tt.language || '', auto: false, duration: Math.round(v.duration || 0) || 0, segs: out };
      }
    }
    return null;
  }

  // target says which video: { kind: 'youtube', id } or { kind: 'dom', n } (a video element of this
  // frame). Without a target, the main video of the page.
  async function getTranscript(target) {
    var result = null;
    var v = null;
    if (target && target.kind === 'youtube') {
      result = await ytTranscript(target.id);
    } else {
      if (target && target.kind === 'dom') {
        var tagged = allVideos().filter(function (x) { return x.getAttribute('data-ai-video') === String(target.n); });
        v = tagged[0] || document.querySelector('video[data-ai-video="' + target.n + '"]');
      } else {
        v = allVideos()[0] || document.querySelector('video');
      }
      var id = (!target && isYouTube()) ? ytIdFromUrl(location.href) : null;
      if (id) result = await ytTranscript(id);
      if (!result || !result.ok) {
        var h = await htmlTranscript(v);
        if (h) result = h;
      }
    }
    if (!result) {
      // No captions: what the page says is offered instead (the app asks the user).
      var pageText = '';
      try { pageText = document.body ? (document.body.innerText || '') : ''; } catch (e) {}
      return {
        ok: false,
        msg: 'This video has no captions that can be read (the page offers no caption track).',
        fallback: clean((document.title || '') + '. ' + pageText, 2500)
      };
    }
    if (result.ok && !result.title) result.title = document.title;
    return result;
  }

  // ---------------------------------------------------------------- the Ask AI button on videos
  // Touching (or hovering) a video, or a thumbnail that links to a YouTube video, shows a small
  // button on that video. Tapping it tells the app which video was meant; the app then asks the
  // user what to know and reads the captions of that video only.

  var videoSeq = 0;
  var askEnabled = false;
  var askRemember = true;
  var askHost = null;
  var askButton = null;
  var askTarget = null;
  var askTimer = 0;
  var lastProbe = 0;
  var askPos = null;
  var askDrag = null;
  var askDragged = false;
  var askShownScroll = 0;
  var ASK_POS_KEY = 'ask_ai_pos';

  function clampNum(v, lo, hi) { return Math.min(Math.max(v, lo), hi); }

  // The place the button was dragged to, kept in the add-on's own storage (not the site's).
  try {
    browser.storage.local.get(ASK_POS_KEY).then(function (res) {
      var p = res && res[ASK_POS_KEY];
      if (p && typeof p.x === 'number' && typeof p.y === 'number') {
        askPos = { x: clampNum(p.x, 0, 1), y: clampNum(p.y, 0, 1) };
      }
    }, function () {});
  } catch (e) {}

  function placeAsk(left, top) {
    if (!askHost) return;
    var w = askHost.offsetWidth || 112;
    var h = askHost.offsetHeight || 34;
    var maxLeft = Math.max(4, window.innerWidth - w - 4);
    var maxTop = Math.max(4, window.innerHeight - h - 4);
    askHost.style.left = clampNum(left, 4, maxLeft) + 'px';
    askHost.style.top = clampNum(top, 4, maxTop) + 'px';
  }

  function saveAskPosition() {
    if (!askHost || !askRemember) return;
    var w = askHost.offsetWidth || 112;
    var h = askHost.offsetHeight || 34;
    var r = askHost.getBoundingClientRect();
    var roomX = Math.max(1, window.innerWidth - w - 8);
    var roomY = Math.max(1, window.innerHeight - h - 8);
    askPos = {
      x: clampNum((r.left - 4) / roomX, 0, 1),
      y: clampNum((r.top - 4) / roomY, 0, 1)
    };
    try {
      var rec = {};
      rec[ASK_POS_KEY] = askPos;
      var saved = browser.storage.local.set(rec);
      if (saved && saved.catch) saved.catch(function () {});
    } catch (e) {}
  }

  function pageTitleClean() {
    return String(document.title || '').replace(/ - YouTube$/, '');
  }

  function videoTarget(v, x, y, pad) {
    if (!v) return null;
    var r = v.getBoundingClientRect();
    if (r.width < 140 || r.height < 80) return null;
    var p = pad || 0;
    if (x < r.left - p || x > r.right + p || y < r.top - p || y > r.bottom + p) return null;
    var id = null;
    if (isYouTube()) {
      id = ytIdFromUrl(location.href);
      if (!id) return null;
    }
    if (!v.hasAttribute('data-ai-video')) v.setAttribute('data-ai-video', String(++videoSeq));
    var n = v.getAttribute('data-ai-video');
    return {
      rect: r,
      title: pageTitleClean(),
      key: id ? 'yt:' + id : 'dom:' + location.href + '#' + n,
      desc: id ? { kind: 'youtube', id: id } : { kind: 'dom', n: n }
    };
  }

  // All elements under the point, including inside open/closed shadow trees.
  function elementsAt(x, y, path) {
    var out = [];
    function add(el) {
      if (el && el.nodeType === 1 && out.indexOf(el) < 0) out.push(el);
    }
    if (path) {
      for (var p = 0; p < path.length; p++) add(path[p]);
    }
    function walk(root, depth) {
      if (!root || depth > 8 || !root.elementsFromPoint) return;
      var els;
      try { els = root.elementsFromPoint(x, y) || []; } catch (e) { return; }
      for (var i = 0; i < els.length; i++) {
        add(els[i]);
        var sr = shadowRootOf(els[i]);
        if (sr) walk(sr, depth + 1);
      }
    }
    walk(document, 0);
    return out;
  }

  // The video under a point of the screen: a video element, or a link to a YouTube video.
  function videoAt(x, y, path) {
    if (path) {
      for (var p = 0; p < path.length; p++) {
        if (path[p] && path[p].tagName === 'VIDEO') {
          var pt = videoTarget(path[p], x, y, 2);
          if (pt) return pt;
        }
      }
    }
    var flat = document.querySelectorAll('video');
    for (var i = 0; i < flat.length; i++) {
      var t = videoTarget(flat[i], x, y, 2);
      if (t) return t;
    }
    var els = elementsAt(x, y, path);
    // A video inside a shadow tree may be covered by its own controls or overlays: check the
    // videos of the shadow roots under the point, not the whole document on every pointer move.
    for (var s = 0; s < els.length; s++) {
      if (els[s].tagName === 'VIDEO') {
        var st = videoTarget(els[s], x, y, 2);
        if (st) return st;
      }
      var sr = shadowRootOf(els[s]);
      if (!sr) continue;
      var shadowVids = sr.querySelectorAll ? sr.querySelectorAll('video') : [];
      for (var sv = 0; sv < shadowVids.length; sv++) {
        var vt = videoTarget(shadowVids[sv], x, y, 2);
        if (vt) return vt;
      }
    }
    for (var j = 0; j < els.length; j++) {
      var link = els[j].closest ? els[j].closest('a[href]') : null;
      if (!link) continue;
      var vid = ytIdFromUrl(link.href);
      if (!vid) continue;
      var lr = link.getBoundingClientRect();
      if (lr.width < 120 || lr.height < 60 || lr.height > window.innerHeight * 0.9) continue;
      var label = link.getAttribute('title') || link.getAttribute('aria-label') || '';
      if (!label) {
        var img = link.querySelector('img[alt]');
        if (img) label = img.getAttribute('alt');
      }
      return { rect: lr, title: clean(label || link.textContent, 120), key: 'yt:' + vid, desc: { kind: 'youtube', id: vid } };
    }
    return null;
  }

  function hideAsk() {
    if (askDrag) return;
    clearTimeout(askTimer);
    askTarget = null;
    if (askHost) askHost.style.display = 'none';
  }

  function onAskClick(e) {
    e.preventDefault();
    e.stopPropagation();
    if (askDragged) {
      askDragged = false;
      return;
    }
    var t = askTarget;
    hideAsk();
    if (!t) return;
    port.postMessage({ type: 'askvideo', key: t.key, title: t.title, desc: t.desc, page: location.href });
  }

  function onAskDown(e) {
    if (!askHost || !askButton || (e.button !== undefined && e.button > 0)) return;
    e.stopPropagation();
    askDragged = false;
    var r = askHost.getBoundingClientRect();
    askDrag = { id: e.pointerId, x: e.clientX, y: e.clientY, left: r.left, top: r.top };
    try { askButton.setPointerCapture(e.pointerId); } catch (err) {}
    clearTimeout(askTimer);
  }

  function onAskMove(e) {
    if (!askDrag || e.pointerId !== askDrag.id) return;
    var dx = e.clientX - askDrag.x;
    var dy = e.clientY - askDrag.y;
    if (Math.abs(dx) < 3 && Math.abs(dy) < 3) return;
    askDragged = true;
    e.preventDefault();
    e.stopPropagation();
    placeAsk(askDrag.left + dx, askDrag.top + dy);
  }

  function onAskUp(e) {
    if (!askDrag || e.pointerId !== askDrag.id) return;
    askDrag = null;
    try { askButton.releasePointerCapture(e.pointerId); } catch (err) {}
    if (askDragged) saveAskPosition();
    if (askHost && askHost.style.display !== 'none') {
      clearTimeout(askTimer);
      askTimer = setTimeout(hideAsk, 4500);
    }
  }

  function setAskEnabled(on, remember) {
    askEnabled = !!on;
    var rememberNow = remember !== false;
    if (askRemember !== rememberNow) {
      askRemember = rememberNow;
      if (!askRemember) {
        askPos = null;
        try {
          var rm = browser.storage.local.remove(ASK_POS_KEY);
          if (rm && rm.catch) rm.catch(function () {});
        } catch (e) {}
      }
    }
    if (!askEnabled) {
      askDrag = null;
      askDragged = false;
      hideAsk();
    }
  }

  function showAsk(t) {
    if (!askEnabled || askDrag) return;
    if (!askHost) {
      askHost = document.createElement('div');
      askHost.style.cssText = 'all:initial;position:fixed;z-index:2147483647;display:none;width:auto;height:auto;pointer-events:auto;';
      var root = askHost.attachShadow({ mode: 'closed' });
      var b = document.createElement('button');
      b.type = 'button';
      b.textContent = '\u2728 Ask AI';
      b.style.cssText = 'all:initial;display:inline-block;font:600 13px system-ui,sans-serif;line-height:1.2;white-space:nowrap;color:#fff;background:rgba(20,20,30,.88);border:1px solid rgba(255,255,255,.5);border-radius:16px;padding:7px 12px;cursor:grab;box-shadow:0 2px 8px rgba(0,0,0,.4);touch-action:none;user-select:none;pointer-events:auto;';
      b.addEventListener('pointerdown', onAskDown, true);
      b.addEventListener('pointermove', onAskMove, true);
      b.addEventListener('pointerup', onAskUp, true);
      b.addEventListener('pointercancel', onAskUp, true);
      b.addEventListener('click', onAskClick, true);
      root.appendChild(b);
      askButton = b;
    }
    var fs = document.fullscreenElement;
    // A child of a fullscreen <video> is not rendered, so use the root then.
    var parent = (fs && fs.tagName !== 'VIDEO' && fs.tagName !== 'IMG') ? fs : document.documentElement;
    if (!parent) parent = document.documentElement;
    if (askHost.parentNode !== parent) parent.appendChild(askHost);
    askTarget = t;
    askHost.style.display = 'block';
    askShownScroll = window.scrollY || 0;
    var r = t.rect;
    if (askRemember && askPos) {
      var w = askHost.offsetWidth || 112;
      var h = askHost.offsetHeight || 34;
      placeAsk(
        4 + askPos.x * Math.max(0, window.innerWidth - w - 8),
        4 + askPos.y * Math.max(0, window.innerHeight - h - 8)
      );
    } else {
      placeAsk(r.left + 8, Math.max(r.top, 0) + 8);
    }
    clearTimeout(askTimer);
    askTimer = setTimeout(hideAsk, 4500);
  }

  function isOnAsk(e, path) {
    if (!askHost) return false;
    if (e.target === askHost || (e.target && askHost.contains(e.target))) return true;
    if (path) {
      for (var i = 0; i < path.length; i++) {
        if (path[i] === askHost || path[i] === askButton) return true;
      }
    }
    return false;
  }

  function probe(e) {
    if (!askEnabled || askDrag) return;
    var path = e.composedPath ? e.composedPath() : null;
    if (isOnAsk(e, path)) return;
    var now = Date.now();
    if (e.type !== 'pointerdown' && now - lastProbe < 150) return;
    lastProbe = now;
    var t = videoAt(e.clientX, e.clientY, path);
    if (t) showAsk(t);
    else if (e.type === 'pointerdown') hideAsk();
  }

  function onAskScroll() {
    if (!askTarget || !askHost || askHost.style.display === 'none') return;
    // Small layout nudges must not hide the button right as it appears; a real page scroll does.
    if (Math.abs((window.scrollY || 0) - askShownScroll) > 32) hideAsk();
  }

  document.addEventListener('pointerdown', probe, true);
  document.addEventListener('pointerover', probe, true);
  document.addEventListener('mousedown', probe, true);
  window.addEventListener('scroll', onAskScroll, true);
  window.addEventListener('resize', hideAsk, true);

  return { report: reportVideo, getTranscript: getTranscript, setAskEnabled: setAskEnabled };
};
