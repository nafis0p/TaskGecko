(function () {
  if (window.__baMediaPlayer) return;
  window.__baMediaPlayer = true;

  var SPEEDS = [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3];
  var MEDIA_EXT = /\.(m3u8|mpd|mp4|m4v|webm|mkv|mov|ogv|ogg|oga|mp3|m4a|aac|opus|wav|flac)(?:$|[?#])/i;
  var states = [];
  var preferredSpeed = 1;
  var preferredRepeat = 'off';
  var preferredBrightness = 100;
  // The plugin's full player replaces the browser's native controls by default.
  var preferredMode = 'custom';
  var hidePrefs = {};
  var hideStyleEl = null;
  var observedRoots = [];
  var toastHost = null;
  var toastTimer = 0;
  var reportTimer = 0;
  var scanTimer = 0;

  function shadowRootOf(el) {
    if (!el) return null;
    try { return el.openOrClosedShadowRoot || el.shadowRoot || null; } catch (e) { return null; }
  }

  function observeShadowRoot(root) {
    if (!root || !window.MutationObserver) return;
    for (var i = 0; i < observedRoots.length; i++) {
      if (observedRoots[i] === root) return;
    }
    if (observedRoots.length >= 80) return;
    observedRoots.push(root);
    try {
      new MutationObserver(function () { scheduleScan(); }).observe(root, {
        childList: true, subtree: true, attributes: true, attributeFilter: ['controls', 'src'],
      });
    } catch (e) {}
  }

  function deepMedia() {
    var out = [];
    var start = Date.now();
    function walk(root, depth) {
      if (!root || depth > 7 || out.length >= 60 || Date.now() - start > 80) return;
      try {
        var found = root.querySelectorAll ? root.querySelectorAll('video,audio') : [];
        for (var i = 0; i < found.length && out.length < 60; i++) {
          if (out.indexOf(found[i]) < 0) out.push(found[i]);
        }
        var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (var j = 0; j < all.length && out.length < 60; j++) {
          if ((j & 63) === 0 && Date.now() - start > 80) return;
          var sr = shadowRootOf(all[j]);
          if (sr) {
            observeShadowRoot(sr);
            walk(sr, depth + 1);
          }
        }
      } catch (e) {}
    }
    walk(document, 0);
    return out;
  }

  function formatTime(sec) {
    if (!isFinite(sec) || sec < 0) return '0:00';
    var s = Math.floor(sec);
    var h = Math.floor(s / 3600);
    var m = Math.floor((s % 3600) / 60);
    var r = s % 60;
    if (h > 0) return h + ':' + (m < 10 ? '0' : '') + m + ':' + (r < 10 ? '0' : '') + r;
    return m + ':' + (r < 10 ? '0' : '') + r;
  }

  function cleanTitle(raw) {
    return String(raw || '').replace(/\s+/g, ' ').trim().slice(0, 120);
  }

  function pageTitle() {
    return cleanTitle(document.title) || location.hostname.replace(/^www\./, '') || 'Video';
  }

  function isBlob(url) { return /^blob:/i.test(String(url || '')); }
  function isData(url) { return /^data:/i.test(String(url || '')); }
  function isHttp(url) { return /^https?:/i.test(String(url || '')); }
  function isPlaylist(url) { return /\.(m3u8|mpd)(?:$|[?#])/i.test(String(url || '')); }

  function baseName(url) {
    try {
      var u = new URL(url, location.href);
      var name = decodeURIComponent((u.pathname.split('/').pop() || '').split('?')[0]);
      if (name && name.length < 110) return name;
    } catch (e) {}
    return '';
  }

  /** Sites whose video URLs are signed/encrypted or hidden in player JSON. */
  function socialPlatform() {
    var h = String(location.hostname || '').toLowerCase();
    if (h === 'youtube.com' || h.endsWith('.youtube.com') || h === 'youtu.be' ||
        h === 'youtube-nocookie.com' || h.endsWith('.youtube-nocookie.com')) return 'youtube';
    if (h === 'facebook.com' || h.endsWith('.facebook.com') || h === 'fb.watch') return 'facebook';
    if (h === 'twitter.com' || h.endsWith('.twitter.com') || h === 'x.com' || h.endsWith('.x.com')) return 'twitter';
    return '';
  }

  function socialReferer(platform, url) {
    if (platform === 'facebook' || /fbcdn\.net|facebook\.com/i.test(url)) return 'https://www.facebook.com/';
    if (platform === 'twitter' || /twimg\.com|twitter\.com|x\.com/i.test(url)) return 'https://twitter.com/';
    if (platform === 'youtube' || /youtube\.com|googlevideo\.com|ytimg\.com/i.test(url)) return 'https://www.youtube.com/';
    return '';
  }

  /** A shareable link to the post/video itself (never an expiring CDN URL). */
  function socialPageUrl(platform, sec) {
    if (platform === 'youtube') {
      var id = '';
      try {
        var m = /[?&]v=([A-Za-z0-9_-]{6,})/.exec(location.search);
        if (m) id = m[1];
        else {
          var parts = location.pathname.split('/').filter(Boolean);
          if ((parts[0] === 'shorts' || parts[0] === 'embed' || parts[0] === 'live') &&
              /^[A-Za-z0-9_-]{6,}$/.test(parts[1] || '')) id = parts[1];
        }
      } catch (e) {}
      if (id) {
        var url = 'https://www.youtube.com/watch?v=' + id;
        var t = Math.floor(Number(sec) || 0);
        if (t > 0) url += '&t=' + t + 's';
        return url;
      }
    }
    if (platform === 'twitter') {
      var sm = /(?:twitter\.com|x\.com)\/[^/]+\/status\/\d+/i.exec(location.pathname);
      if (sm) return 'https://twitter.com' + sm[0];
    }
    return String(location.href || '').split('#')[0];
  }

  function unescapeMediaUrl(raw) {
    return String(raw || '')
      .replace(/\\u0026/gi, '&')
      .replace(/\\u0025/gi, '%')
      .replace(/\\\//g, '/')
      .replace(/&amp;/g, '&')
      .trim();
  }

  /** Reads a balanced JSON object following marker inside an inline script. */
  function jsonAfter(text, marker) {
    var idx = text.indexOf(marker);
    if (idx < 0) return null;
    var start = text.indexOf('{', idx + marker.length);
    if (start < 0) return null;
    var depth = 0;
    var inStr = false;
    var esc = false;
    for (var i = start; i < text.length && i < start + 400000; i++) {
      var c = text.charAt(i);
      if (inStr) {
        if (esc) esc = false;
        else if (c === '\\') esc = true;
        else if (c === '"') inStr = false;
        continue;
      }
      if (c === '"') inStr = true;
      else if (c === '{') depth++;
      else if (c === '}') {
        depth--;
        if (depth === 0) {
          try { return JSON.parse(text.slice(start, i + 1)); } catch (e) { return null; }
        }
      }
    }
    return null;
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

  /** YouTube plays MSE blobs; progressive URLs with audio+video come from its player response. */
  function youtubeDirectUrls() {
    var out = [];
    var seen = {};
    var texts = scriptTexts();
    for (var i = 0; i < texts.length && out.length < 12; i++) {
      var text = texts[i];
      if (text.indexOf('streamingData') < 0) continue;
      var root = text.indexOf('ytInitialPlayerResponse') >= 0
        ? jsonAfter(text, 'ytInitialPlayerResponse') : null;
      if (!root) root = jsonAfter(text, 'streamingData');
      var sd = root && (root.streamingData || (root.url ? root : null));
      if (!sd) continue;
      var lists = [sd.formats || [], sd.adaptiveFormats || []];
      for (var li = 0; li < lists.length; li++) {
        for (var j = 0; j < lists[li].length && out.length < 12; j++) {
          var f = lists[li][j];
          if (!f || typeof f.url !== 'string' || !/^https:/i.test(f.url) || seen[f.url]) continue;
          var mime = String(f.mimeType || f.type || '').split(';')[0].trim();
          if (mime && !/^video\/|^audio\//i.test(mime)) continue;
          seen[f.url] = true;
          var codecs = String(f.mimeType || '');
          out.push({
            url: f.url,
            mime: mime,
            kind: /^audio\//i.test(mime) ? 'audio' : 'video',
            progressive: li === 0 && (!!f.audioQuality || !!f.audioBitrate ||
              /(mp4a|opus|aac|vorbis)/i.test(codecs)),
            title: (f.qualityLabel || f.quality || (li === 0 ? 'Video' : 'Video only')) +
              (mime ? ' ' + mime : ''),
          });
        }
      }
      if (out.length) break;
    }
    out.sort(function (a, b) { return (b.progressive ? 1 : 0) - (a.progressive ? 1 : 0); });
    return out;
  }

  /** Facebook hides progressive mp4 URLs in escaped JSON fields (hd_src, playable_url, ...). */
  function facebookDirectUrls() {
    var out = [];
    var seen = {};
    function add(raw, title, priority) {
      var u = unescapeMediaUrl(raw);
      if (!/^https:\/\//i.test(u) || seen[u]) return;
      if (!/(fbcdn\.net|facebook\.com)/i.test(u) || !/\.mp4(?:$|[?#])/i.test(u)) return;
      seen[u] = true;
      out.push({ url: u, mime: 'video/mp4', kind: 'video', title: title, progressive: priority });
    }
    var texts = scriptTexts();
    var keyRe = /"(?:browser_native_hd_url|playable_url_quality_hd|hd_src|browser_native_sd_url|playable_url|sd_src)"\s*:\s*"([^"]+)"/gi;
    for (var i = 0; i < texts.length; i++) {
      var norm = texts[i].replace(/\\\//g, '/').replace(/\\u0026/gi, '&').replace(/\\u0025/gi, '%');
      var m;
      while ((m = keyRe.exec(norm)) && out.length < 12) {
        var key = m[0].split('"')[1];
        add(m[1], /hd|quality_hd/i.test(key) ? 'Facebook HD' : 'Facebook video', /hd|quality_hd/i.test(key));
      }
      var urlRe = /https?:\/\/[^"'\s<>\\]+?\.mp4(?:\?[^"'\s<>\\]*)?/gi;
      var guard = 0;
      while ((m = urlRe.exec(norm)) && guard < 20 && out.length < 12) {
        guard++;
        add(m[0], 'Facebook video', false);
      }
    }
    out.sort(function (a, b) { return (b.progressive ? 1 : 0) - (a.progressive ? 1 : 0); });
    return out;
  }

  /** Twitter/X uses signed video.twimg.com variants (mp4 is directly downloadable; m3u8 is not). */
  function twitterDirectUrls() {
    var out = [];
    var seen = {};
    var texts = scriptTexts();
    var re = /https?:\/\/video\.twimg\.com\/[^"'\s<>\\]+?\.mp4(?:\?[^"'\s<>\\]*)?/gi;
    for (var i = 0; i < texts.length && out.length < 12; i++) {
      var norm = texts[i].replace(/\\\//g, '/').replace(/\\u0026/gi, '&');
      var m;
      var guard = 0;
      re.lastIndex = 0;
      while ((m = re.exec(norm)) && guard < 20 && out.length < 12) {
        guard++;
        var u = unescapeMediaUrl(m[0]);
        if (seen[u]) continue;
        seen[u] = true;
        out.push({ url: u, mime: 'video/mp4', kind: 'video', title: 'X / Twitter video', progressive: true });
      }
      re.lastIndex = 0;
    }
    return out;
  }

  function socialDirectUrls(platform) {
    if (platform === 'youtube') return youtubeDirectUrls();
    if (platform === 'facebook') return facebookDirectUrls();
    if (platform === 'twitter') return twitterDirectUrls();
    return [];
  }

  // Site-specific "hide distracting elements" rules, applied only on YouTube and Facebook.
  var HIDE_PRESETS = {
    youtube: [
      {
        key: 'ytShorts', label: 'Hide Shorts',
        css: [
          'ytd-reel-shelf-renderer',
          'ytd-rich-section-renderer:has(ytd-reel-shelf-renderer)',
          'ytd-shorts', 'ytm-shorts-lockup-view-model',
          'ytd-rich-item-renderer:has(a[href^="/shorts/"])',
          'ytd-grid-video-renderer:has(a[href^="/shorts/"])',
          'ytd-video-renderer:has(a[href^="/shorts/"])',
          'ytd-compact-video-renderer:has(a[href^="/shorts/"])',
          'ytd-guide-entry-renderer:has(a[href^="/shorts"])',
          'ytd-mini-guide-entry-renderer:has(a[href^="/shorts"])',
        ],
      },
      {
        key: 'ytRecommended', label: 'Hide recommended',
        css: [
          'ytd-watch-next-secondary-results-renderer #items',
          '#related ytd-compact-video-renderer',
          'ytd-secondary-search-container-renderer',
          'ytd-recommendations-shelf-header-renderer',
          'ytd-watch-next-secondary-results-renderer a[href^="/shorts/"]',
        ],
      },
      {
        key: 'ytComments', label: 'Hide comments',
        css: ['ytd-comments', '#comments', 'ytd-comment-thread-renderer'],
      },
      {
        key: 'ytAutoplay', label: 'Hide autoplay countdown',
        css: [
          'ytd-autoplay-toggle-renderer',
          '.ytp-autonav-toggle-button-container',
          '.ytp-autonav-endscreen-countdown-overlay',
        ],
      },
    ],
    facebook: [
      {
        key: 'fbReels', label: 'Hide Reels',
        css: [
          'a[href*="/reel/"]',
          'div[role="feed"] > div:has(a[href*="/reel/"])',
          '[aria-label*="Reels" i]',
        ],
      },
      {
        key: 'fbRecommended', label: 'Hide suggested posts',
        css: [
          '[aria-label*="Suggested" i]',
          '[aria-label*="Recommended" i]',
          '[aria-label*="People you may know" i]',
          'div[role="feed"] > div:has([aria-label*="Suggested" i])',
          'div[role="feed"] > div:has([aria-label*="Recommended" i])',
        ],
      },
      {
        key: 'fbComments', label: 'Hide comments',
        css: ['[data-testid*="comment" i]', '[aria-label="Comments"]'],
      },
      {
        key: 'fbSidebar', label: 'Hide right sidebar',
        css: ['div[role="complementary"]'],
      },
    ],
  };

  function hideKey(key) { return 'baHide_' + key; }

  function hideOptions(platform) { return HIDE_PRESETS[platform] || []; }

  function loadHidePrefs() {
    var keys = [];
    for (var p in HIDE_PRESETS) {
      var opts = HIDE_PRESETS[p];
      for (var i = 0; i < opts.length; i++) keys.push(hideKey(opts[i].key));
    }
    try {
      var req = browser.storage.local.get(keys);
      if (req && req.then) {
        req.then(function (v) {
          if (!v) return;
          for (var p2 in HIDE_PRESETS) {
            var opts2 = HIDE_PRESETS[p2];
            for (var j = 0; j < opts2.length; j++) {
              hidePrefs[opts2[j].key] = !!v[hideKey(opts2[j].key)];
            }
          }
          applySocialHides();
          renderHideAll();
        }, function () {});
      }
    } catch (e) {}
  }

  function saveHidePref(key) {
    try {
      var rec = {};
      rec[hideKey(key)] = !!hidePrefs[key];
      browser.storage.local.set(rec);
    } catch (e) {}
  }

  function applySocialHides() {
    var platform = socialPlatform();
    var opts = hideOptions(platform);
    var rules = [];
    for (var i = 0; i < opts.length; i++) {
      if (!hidePrefs[opts[i].key]) continue;
      for (var j = 0; j < opts[i].css.length; j++) {
        rules.push(opts[i].css[j] + ' { display: none !important; }');
      }
    }
    if (!hideStyleEl) {
      hideStyleEl = document.createElement('style');
      hideStyleEl.id = 'ba-social-hides';
      (document.head || document.documentElement).appendChild(hideStyleEl);
    }
    hideStyleEl.textContent = rules.join('\n');
  }

  function renderHideSection(st) {
    if (!st || !st.hideSection) return;
    var wrap = st.hideSection;
    wrap.textContent = '';
    var platform = socialPlatform();
    var opts = hideOptions(platform);
    if (!opts.length) return;
    var label = document.createElement('div');
    label.className = 'ba-settings-label';
    label.textContent = (platform === 'youtube' ? 'YouTube' : 'Facebook') + ' \u00b7 hide distractions';
    wrap.appendChild(label);
    var row = document.createElement('div');
    row.className = 'ba-settings-row';
    for (var i = 0; i < opts.length; i++) {
      (function (opt) {
        var b = makeButton((hidePrefs[opt.key] ? '\u2713 ' : '') + opt.label, opt.label, 'wide');
        b.classList.toggle('on', !!hidePrefs[opt.key]);
        b.addEventListener('click', function () {
          hidePrefs[opt.key] = !hidePrefs[opt.key];
          saveHidePref(opt.key);
          applySocialHides();
          renderHideAll();
        });
        row.appendChild(b);
      })(opts[i]);
    }
    wrap.appendChild(row);
  }

  function renderHideAll() {
    for (var i = 0; i < states.length; i++) renderHideSection(states[i]);
  }

  function mediaKindFor(el, url, mime) {
    var tag = el && el.tagName ? String(el.tagName).toLowerCase() : '';
    if (isPlaylist(url) || /mpegurl|dash\+xml/i.test(String(mime || ''))) return 'stream';
    if (tag === 'audio' || /^audio\//i.test(String(mime || '')) || /\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)(?:$|[?#])/i.test(String(url || ''))) return 'audio';
    return 'video';
  }

  function elementSources(el) {
    var out = [];
    var seen = {};
    function add(raw, mime) {
      var url = String(raw || '').trim();
      if (!url) return;
      try { url = new URL(url, location.href).href; } catch (e) { return; }
      if (url.indexOf('javascript:') === 0) return;
      if (seen[url]) return;
      seen[url] = true;
      out.push({ url: url, mime: String(mime || '') });
    }
    try {
      add(el.currentSrc, el.getAttribute('type') || '');
      add(el.src, el.getAttribute('type') || '');
      var sources = el.querySelectorAll ? el.querySelectorAll('source') : [];
      for (var i = 0; i < sources.length; i++) {
        add(sources[i].src || sources[i].getAttribute('src'), sources[i].getAttribute('type') || '');
      }
    } catch (e) {}
    return out;
  }

  function bestMediaUrl(el) {
    var list = elementSources(el);
    var i;
    for (i = 0; i < list.length; i++) {
      if (isHttp(list[i].url) && !isPlaylist(list[i].url)) return list[i].url;
    }
    for (i = 0; i < list.length; i++) {
      if (isHttp(list[i].url)) return list[i].url;
    }
    for (i = 0; i < list.length; i++) {
      if (isData(list[i].url)) return list[i].url;
    }
    for (i = 0; i < list.length; i++) {
      if (isBlob(list[i].url)) return list[i].url;
    }
    return '';
  }

  function toast(text) {
    if (!document.documentElement) return;
    if (!toastHost) {
      toastHost = document.createElement('div');
      toastHost.id = 'ba-media-toast';
      toastHost.style.cssText = 'all:initial;position:fixed;left:50%;bottom:28px;transform:translateX(-50%);' +
        'z-index:2147483647;pointer-events:none;display:none;max-width:88vw;';
      var root = toastHost.attachShadow ? toastHost.attachShadow({ mode: 'closed' }) : toastHost;
      var boxEl = document.createElement('div');
      boxEl.style.cssText = 'font:600 13px/1.35 system-ui,-apple-system,sans-serif;color:#fff;' +
        'background:rgba(18,18,26,.94);border:1px solid rgba(255,255,255,.18);border-radius:10px;' +
        'padding:9px 14px;box-shadow:0 4px 18px rgba(0,0,0,.4);text-align:center;';
      root.appendChild(boxEl);
      toastHost.__box = boxEl;
    }
    var parent = document.documentElement;
    if (toastHost.parentNode !== parent) parent.appendChild(toastHost);
    toastHost.__box.textContent = text;
    toastHost.style.display = 'block';
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () {
      if (toastHost) toastHost.style.display = 'none';
    }, 2400);
  }

  function copyText(text) {
    if (!text) return Promise.resolve(false);
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(text).then(function () { return true; }, function () {
        return Promise.resolve(legacyCopy(text));
      });
    }
    return Promise.resolve(legacyCopy(text));
  }

  function legacyCopy(text) {
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0;';
      (document.body || document.documentElement).appendChild(ta);
      ta.select();
      var ok = document.execCommand('copy');
      ta.remove();
      return ok;
    } catch (e) { return false; }
  }

  function savePrefs() {
    try {
      browser.storage.local.set({
        baMediaSpeed: preferredSpeed,
        baMediaRepeat: preferredRepeat,
        baMediaLoop: preferredRepeat !== 'off',
        baMediaBrightness: preferredBrightness,
        baMediaMode2: preferredMode,
      });
    } catch (e) {}
  }

  function loadPrefs() {
    try {
      // baMediaMode2 replaces the old baMediaMode preference: existing installs that had the
      // old "native" (controls-only) mode are upgraded to the full custom player.
      var p = browser.storage.local.get(['baMediaSpeed', 'baMediaRepeat', 'baMediaLoop', 'baMediaBrightness', 'baMediaMode2']);
      if (p && p.then) {
        p.then(function (v) {
          if (!v) return;
          if (typeof v.baMediaSpeed === 'number' && v.baMediaSpeed >= 0.25 && v.baMediaSpeed <= 4) {
            preferredSpeed = Math.round(v.baMediaSpeed * 100) / 100;
            applySpeedEverywhere();
          }
          if (v.baMediaRepeat === 'off' || v.baMediaRepeat === 'all' || v.baMediaRepeat === 'one') {
            preferredRepeat = v.baMediaRepeat;
            applyRepeatEverywhere();
          } else if (typeof v.baMediaLoop === 'boolean') {
            preferredRepeat = v.baMediaLoop ? 'one' : 'off';
            applyRepeatEverywhere();
          }
          if (typeof v.baMediaBrightness === 'number' && v.baMediaBrightness >= 25 && v.baMediaBrightness <= 200) {
            preferredBrightness = Math.round(v.baMediaBrightness);
            applyBrightnessEverywhere();
          }
          if (v.baMediaMode2 === 'custom' || v.baMediaMode2 === 'native') {
            preferredMode = v.baMediaMode2;
            applyModeEverywhere();
          } else {
            savePrefs();
          }
        }, function () {});
      }
    } catch (e) {}
  }

  function applySpeedEverywhere() {
    for (var i = 0; i < states.length; i++) {
      try { states[i].el.playbackRate = preferredSpeed; } catch (e) {}
      updateState(states[i]);
    }
  }

  function setPreferredSpeed(value) {
    var v = Number(value);
    if (!isFinite(v)) v = 1;
    v = Math.max(0.25, Math.min(4, Math.round(v * 100) / 100));
    preferredSpeed = v;
    savePrefs();
    applySpeedEverywhere();
  }

  function applyBrightness(st) {
    var el = st && st.el;
    if (!el || !el.style) return;
    if (st.origFilter == null) st.origFilter = el.style.filter || '';
    var pct = Math.max(25, Math.min(200, Math.round(Number(preferredBrightness) || 100)));
    var base = st.origFilter || '';
    try {
      if (Math.abs(pct - 100) < 0.5) {
        if (base) el.style.filter = base;
        else el.style.removeProperty('filter');
      } else {
        var b = 'brightness(' + (pct / 100).toFixed(2) + ')';
        el.style.filter = base ? base + ' ' + b : b;
      }
    } catch (e) {}
  }

  function applyBrightnessEverywhere() {
    for (var i = 0; i < states.length; i++) {
      applyBrightness(states[i]);
      updateState(states[i]);
    }
  }

  function setPreferredBrightness(value, save) {
    var v = Number(value);
    if (!isFinite(v)) v = 100;
    preferredBrightness = Math.max(25, Math.min(200, Math.round(v)));
    applyBrightnessEverywhere();
    if (save) savePrefs();
  }

  function applyRepeatEverywhere() {
    var loop = preferredRepeat !== 'off';
    for (var i = 0; i < states.length; i++) {
      try { states[i].el.loop = loop; } catch (e) {}
      updateState(states[i]);
    }
  }

  function repeatTitle(mode) {
    if (mode === 'one') return 'Repeat 1';
    if (mode === 'all') return 'Repeat all';
    return 'Repeat off';
  }

  function repeatIcon(mode) {
    if (mode === 'one') return 'repeat_1';
    if (mode === 'all') return 'repeat';
    return 'repeat_off';
  }

  function cycleRepeat() {
    preferredRepeat = preferredRepeat === 'off' ? 'all' : preferredRepeat === 'all' ? 'one' : 'off';
    savePrefs();
    applyRepeatEverywhere();
    toast(repeatTitle(preferredRepeat));
  }

  function css() {
    return [
      ':host { all: initial; }',
      '*, *::before, *::after { box-sizing: border-box; }',
      '.ba-wrap { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; }',
      'button, input { font: inherit; }',
      'button { -webkit-tap-highlight-color: transparent; }',
      '.ba-panel {',
      '  position: absolute; left: 0; right: 0; bottom: 0; margin: 6px; padding: 7px 9px;',
      '  display: none; flex-direction: column; gap: 5px; pointer-events: auto;',
      '  background: rgba(16,16,24,.92); color: #fff; border: 1px solid rgba(255,255,255,.14);',
      '  border-radius: 12px; box-shadow: 0 4px 18px rgba(0,0,0,.45);',
      '  font: 12px/1.2 system-ui,-apple-system,"Segoe UI",sans-serif;',
      '  backdrop-filter: blur(8px); -webkit-backdrop-filter: blur(8px);',
      '}',
      '.ba-wrap.custom .ba-panel { display: flex; }',
      '.ba-titlebar {',
      '  position: absolute; left: 0; right: 0; top: 0; display: none; align-items: center; gap: 8px;',
      '  padding: 8px 126px 8px 10px; pointer-events: none; color: #fff;',
      '  background: linear-gradient(rgba(0,0,0,.68), rgba(0,0,0,0));',
      '  font: 600 13px/1.3 system-ui,-apple-system,"Segoe UI",sans-serif;',
      '}',
      '.ba-wrap.custom .ba-titlebar { display: flex; }',
      '.ba-title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;',
      '  text-shadow: 0 1px 3px rgba(0,0,0,.8); }',
      '.ba-row { display: flex; align-items: center; gap: 6px; min-width: 0; }',
      '.ba-row.actions { flex-wrap: wrap; }',
      '.ba-btn {',
      '  border: 0; background: rgba(255,255,255,.12); color: #fff; border-radius: 8px;',
      '  min-width: 30px; height: 30px; padding: 0 7px; cursor: pointer;',
      '  display: inline-flex; align-items: center; justify-content: center; gap: 5px;',
      '  font-size: 13px; line-height: 1; white-space: nowrap; touch-action: manipulation;',
      '}',
      '.ba-btn:hover { background: rgba(255,255,255,.22); }',
      '.ba-btn:active { background: rgba(255,138,61,.45); }',
      '.ba-btn.on { background: #ff8a3d; color: #17130f; font-weight: 700; }',
      '.ba-btn.wide { padding: 0 9px; }',
      '.ba-icon { width: 16px; height: 16px; display: block; flex: none; pointer-events: none; }',
      '.ba-btn-txt { pointer-events: none; }',
      '.ba-time { font-variant-numeric: tabular-nums; font-size: 11px; color: #d8d8e6; white-space: nowrap; }',
      '.ba-seek { flex: 1; min-width: 40px; height: 20px; margin: 0; accent-color: #ff8a3d; cursor: pointer; }',
      '.ba-vol, .ba-bright { width: 58px; height: 20px; margin: 0; accent-color: #ff8a3d; cursor: pointer; }',
      '.ba-trigger {',
      '  position: absolute; top: 6px; left: 6px; z-index: 6; display: none;',
      '  pointer-events: auto; width: 30px; height: 30px; min-width: 30px; padding: 0; border-radius: 50%;',
      '  background: rgba(16,16,24,.82); border: 1px solid rgba(255,255,255,.25);',
      '  box-shadow: 0 2px 8px rgba(0,0,0,.4); font-size: 15px;',
      '}',
      '.ba-wrap.native .ba-trigger, .ba-wrap.custom .ba-trigger { display: inline-flex; }',
      '.ba-strip {',
      '  position: absolute; top: 6px; right: 6px; z-index: 6; display: none; align-items: center; gap: 4px;',
      '  padding: 3px; pointer-events: auto; background: rgba(16,16,24,.86);',
      '  border: 1px solid rgba(255,255,255,.2); border-radius: 12px;',
      '  box-shadow: 0 2px 10px rgba(0,0,0,.4);',
      '}',
      '.ba-wrap.native .ba-strip, .ba-wrap.custom .ba-strip { display: flex; }',
      '.ba-strip .ba-btn { min-width: 32px; height: 30px; border-radius: 9px; font-size: 14px; }',
      '.ba-lock { pointer-events: auto; width: 30px; height: 30px; min-width: 30px; padding: 0; }',
      '.ba-unlock { position: absolute; top: 6px; right: 6px; z-index: 12; display: none; pointer-events: auto;',
      '  width: 34px; height: 34px; min-width: 34px; padding: 0; border-radius: 50%;',
      '  background: rgba(16,16,24,.84); border: 1px solid rgba(255,255,255,.25); }',
      '.ba-wrap.custom.locked .ba-unlock { display: inline-flex; }',
      '.ba-wrap.locked .ba-panel, .ba-wrap.locked .ba-strip, .ba-wrap.locked .ba-trigger,',
      '.ba-wrap.locked .ba-titlebar, .ba-wrap.locked .ba-settings, .ba-wrap.locked .ba-menu,',
      '.ba-wrap.locked .ba-playlists, .ba-wrap.locked .ba-captions, .ba-wrap.locked .ba-speed,',
      '.ba-wrap.locked .ba-sheet { display: none !important; }',
      '.ba-menu, .ba-playlists, .ba-captions, .ba-speed {',
      '  position: fixed; left: 8px; right: 8px; bottom: 8px; max-height: 62vh; overflow-y: auto;',
      '  display: none; pointer-events: auto; color: #fff; background: rgba(16,16,24,.97);',
      '  border: 1px solid rgba(255,255,255,.16); border-radius: 14px;',
      '  box-shadow: 0 10px 34px rgba(0,0,0,.55); padding: 10px; z-index: 30;',
      '  font: 12px/1.35 system-ui,-apple-system,"Segoe UI",sans-serif;',
      '}',
      '.ba-wrap.menu-open .ba-menu, .ba-wrap.playlists-open .ba-playlists,',
      '.ba-wrap.captions-open .ba-captions, .ba-wrap.speed-open .ba-speed { display: block; }',
      '.ba-menu { left: auto; right: 8px; width: min(220px, calc(100vw - 16px)); }',
      '.ba-speed-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 6px; margin-top: 8px; }',
      '.ba-speed-grid .ba-btn { width: 100%; height: 34px; padding: 0 2px; }',
      '.ba-speed-row { display: flex; align-items: center; gap: 8px; margin-top: 10px; }',
      '.ba-speed-slider { flex: 1; min-width: 0; height: 20px; margin: 0; accent-color: #ff8a3d; cursor: pointer; }',
      '.ba-speed-val { min-width: 48px; text-align: right; color: #ffb37c; font-variant-numeric: tabular-nums; }',
      '.ba-bright-wide { flex: 1; min-width: 60px; height: 20px; margin: 0; accent-color: #ff8a3d; }',
      '.ba-menu-btn { display: block; width: 100%; text-align: left; height: 36px; margin-top: 5px;',
      '  border-radius: 9px; padding: 0 10px; justify-content: flex-start; }',
      '.ba-playlist-row { display: flex; align-items: center; gap: 6px; padding: 8px 0;',
      '  border-top: 1px solid rgba(255,255,255,.12); }',
      '.ba-grow { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }',
      '.ba-input { width: 100%; padding: 7px 9px; border-radius: 8px; border: 1px solid rgba(255,255,255,.25);',
      '  background: rgba(255,255,255,.1); color: #fff; font: 12px system-ui; }',
      '.ba-caption-line { padding: 5px 0; border-top: 1px solid rgba(255,255,255,.08); word-break: break-word; }',
      '.ba-caption-time { color: #ffb37c; font-variant-numeric: tabular-nums; margin-right: 8px; }',
      '.ba-wrap.settings-open .ba-trigger { background: #ff8a3d; color: #17130f; }',
      '.ba-settings {',
      '  position: fixed; left: 8px; right: 8px; bottom: 8px; max-height: 68vh; overflow-y: auto;',
      '  display: none; pointer-events: auto; color: #fff; background: rgba(16,16,24,.97);',
      '  border: 1px solid rgba(255,255,255,.16); border-radius: 14px;',
      '  box-shadow: 0 10px 34px rgba(0,0,0,.55); padding: 10px; z-index: 25;',
      '  font: 12px/1.35 system-ui,-apple-system,"Segoe UI",sans-serif;',
      '}',
      '.ba-wrap.settings-open .ba-settings { display: block; }',
      '.ba-settings-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px; }',
      '.ba-settings-title { font-weight: 700; font-size: 13px; }',
      '.ba-mode-note { color: #b9b9cc; font-size: 11px; margin-bottom: 6px; }',
      '.ba-mode-btn { width: 100%; height: 34px; margin-bottom: 8px; font-weight: 600; }',
      '.ba-settings-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-top: 6px; }',
      '.ba-settings-label { color: #b9b9cc; font-size: 10.5px; text-transform: uppercase; letter-spacing: .05em; margin-top: 9px; }',
      '.ba-sheet {',
      '  position: fixed; left: 8px; right: 8px; bottom: 8px; max-height: 62vh; overflow-y: auto;',
      '  display: none; pointer-events: auto; color: #fff; background: rgba(16,16,24,.97);',
      '  border: 1px solid rgba(255,255,255,.16); border-radius: 14px;',
      '  box-shadow: 0 10px 34px rgba(0,0,0,.55); padding: 10px; z-index: 20;',
      '  font: 12px/1.35 system-ui,-apple-system,"Segoe UI",sans-serif;',
      '}',
      '.ba-wrap.sheet-open .ba-sheet { display: block; }',
      '.ba-sheet-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; }',
      '.ba-sheet-title { font-weight: 700; font-size: 13px; }',
      '.ba-link { padding: 8px 0; border-top: 1px solid rgba(255,255,255,.12); }',
      '.ba-link:first-of-type { border-top: 0; }',
      '.ba-link-title { font-weight: 600; font-size: 12px; word-break: break-word; }',
      '.ba-link-url { color: #b9b9cc; font-size: 10.5px; margin-top: 2px; word-break: break-all; max-height: 34px; overflow: hidden; }',
      '.ba-link-meta { color: #ffb37c; font-size: 10px; margin-top: 2px; text-transform: uppercase; letter-spacing: .04em; }',
      '.ba-link-actions { display: flex; gap: 6px; margin-top: 6px; flex-wrap: wrap; }',
      '.ba-empty { color: #b9b9cc; padding: 10px 2px; }',
    ].join('\n');
  }

  function makeButton(label, title, cls) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'ba-btn' + (cls ? ' ' + cls : '');
    b.textContent = label;
    b.title = title;
    b.setAttribute('aria-label', title);
    return b;
  }

  // Inline SVG icons for the in-page player. The extension content script cannot load the
  // app's Android assets/icons files, so these are bundled as lightweight path data.
  var ICON_PATHS = {
    play: ['M8 5v14l11-7z'],
    pause: ['M6 5h4v14H6zm8 0h4v14h-4z'],
    volume: ['M3 9v6h4l5 5V4L7 9H3zm13.5 3a4.5 4.5 0 0 0-2.5-4v8a4.5 4.5 0 0 0 2.5-4zM14 3.23v2.06a7 7 0 0 1 0 13.42v2.06a9 9 0 0 0 0-17.54z'],
    volume_mute: ['m21.707 20.293l-2.023-2.023A9.57 9.57 0 0 0 21.999 12c0-4.091-2.472-7.453-5.999-9v2c2.387 1.386 3.999 4.047 3.999 7a8.1 8.1 0 0 1-1.672 4.913l-1.285-1.285C17.644 14.536 18 13.19 18 12c0-1.771-.775-3.9-2-5v7.586l-2-2V4a1 1 0 0 0-1.554-.832L7.727 6.313l-4.02-4.02l-1.414 1.414l18 18zM12 5.868v4.718L9.169 7.755zM4 17h2.697l5.748 3.832a1 1 0 0 0 1.027.05A1 1 0 0 0 14 20v-1.879l-2-2v2.011l-4.445-2.964c-.025-.017-.056-.02-.082-.033a1 1 0 0 0-.382-.116C7.059 15.016 7.032 15 7 15H4V9h.879L3.102 7.223A2 2 0 0 0 2 9v6c0 1.103.897 2 2 2'],
    speed: ['M20.38 8.57l-1.23 1.85a8 8 0 0 1-.22 7.58H5.07A8 8 0 0 1 15.58 6.85l1.85-1.23A10 10 0 0 0 3.35 19a2 2 0 0 0 1.72 1h13.85a2 2 0 0 0 1.74-1 10 10 0 0 0-.28-10.43zM10.59 15.41a2 2 0 0 0 2.83 0l5.66-8.49-8.49 5.66a2 2 0 0 0 0 2.83z'],
    brightness: ['M20 8.69V4h-4.69L12 .69 8.69 4H4v4.69L.69 12 4 15.31V20h4.69L12 23.31 15.31 20H20v-4.69L23.31 12 20 8.69zM12 18c-3.31 0-6-2.69-6-6s2.69-6 6-6 6 2.69 6 6-2.69 6-6 6zm0-10c-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4-1.79-4-4-4z'],
    repeat: ['M11 5.466V4H5a4 4 0 0 0-3.584 5.777a.5.5 0 1 1-.896.446A5 5 0 0 1 5 3h6V1.534a.25.25 0 0 1 .41-.192l2.36 1.966c.12.1.12.284 0 .384l-2.36 1.966a.25.25 0 0 1-.41-.192m3.81.086a.5.5 0 0 1 .67.225A5 5 0 0 1 11 13H5v1.466a.25.25 0 0 1-.41.192l-2.36-1.966a.25.25 0 0 1 0-.384l2.36-1.966a.25.25 0 0 1 .41.192V12h6a4 4 0 0 0 3.585-5.777a.5.5 0 0 1 .225-.67Z'],
    pip: ['M19 11h-8v6h8v-6zm4 8V5c0-1.1-.9-2-2-2H3c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h18c1.1 0 2-.9 2-2zm-2 .01H3V4.99h18v14.02z'],
    fullscreen: ['M7 14H5v5h5v-2H7v-3zm-2-4h2V7h3V5H5v5zm12 7h-3v2h5v-5h-2v3zM14 5v2h3v3h2V5h-5z'],
    fullscreen_exit: ['M5 16h3v3h2v-5H5v2zm3-8H5v2h5V5H8v3zm6 11h2v-3h3v-2h-5v5zm2-11V5h-2v5h5V8h-3z'],
    download: ['M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z'],
    copy: ['M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z'],
    playlist_add: ['M14 10H3v2h11v-2zm0-4H3v2h11V6zm4 8v-4h-2v4h-4v2h4v4h2v-4h4v-2h-4zM3 16h7v-2H3v2z'],
    switch: ['M6.99 11 3 15l3.99 4v-3H14v-2H6.99v-3zM21 9l-3.99-4v3H10v2h7.01v3L21 9z'],
  };
  var ICON_VIEWBOX = {
    repeat: '0 0 16 16',
  };
  var ICON_ELEMENTS = {
    repeat_1: [
      { tag: 'path', attrs: { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'stroke-width': '1.5', d: 'M20.6 5.41H7.4c-.67 0-1 0-1.28.04a4 4 0 0 0-3.4 3.4c-.04.28-.04.61-.04 1.28m.72 8.44h13.22c.65 0 .97 0 1.24-.03a4 4 0 0 0 3.42-3.42c.04-.27.04-.6.04-1.25' } },
      { tag: 'path', attrs: { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'stroke-width': '1.5', d: 'm18.6 1.71l.86.87c1.33 1.33 2 2 2 2.83s-.66 1.5-2 2.83l-.87.87M5.42 22.29l-.88-.88c-1.33-1.34-2-2-2-2.83s.66-1.5 2-2.83l.88-.89' } },
      { tag: 'path', attrs: { fill: 'currentColor', opacity: '.2', d: 'M21.24 5.41v5.18c0 3.77 0 5.66-1.17 6.83s-3.06 1.17-6.83 1.17H2.76V13.4c0-3.77 0-5.66 1.17-6.83S7 5.41 10.76 5.41z' } },
      { tag: 'path', attrs: { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'stroke-width': '1.5', d: 'm10.4 9.88l.53-.34c.68-.43 1.02-.65 1.28-.5c.26.14.26.54.26 1.34v4.83' } },
    ],
    repeat_off: [
      { tag: 'path', attrs: { fill: 'currentColor', opacity: '.2', d: 'M21.2 5.41v5.18c0 3.77 0 5.66-1.18 6.83c-1.17 1.17-3.05 1.17-6.83 1.17H2.71V13.4c0-3.77 0-5.66 1.18-6.83C5.06 5.4 6.94 5.4 10.71 5.4z' } },
      { tag: 'path', attrs: { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'stroke-width': '1.5', d: 'm2.67 2.67l18.66 18.66M9.4 5.41h11.2M2.68 10.13c0-.67 0-1 .04-1.28A3.9 3.9 0 0 1 5.58 5.6M3.4 18.57h13.22c.65 0 .97 0 1.24-.03q.3-.04.57-.1m2.89-4.57c0 .65 0 .98-.04 1.25a3.6 3.6 0 0 1-.67 1.71M18.6 1.71l.86.87c1.33 1.33 2 2 2 2.83s-.66 1.5-2 2.83l-.87.87' } },
      { tag: 'path', attrs: { fill: 'none', stroke: 'currentColor', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'stroke-width': '1.5', d: 'm5.42 22.29l-.88-.88c-1.33-1.34-2-2-2-2.83s.66-1.5 2-2.83l.88-.89' } },
    ],
    background_play: [
      { tag: "path", attrs: { fill: "none", stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "2", d: "M2 13.565C2 11.512 4 11 6 11v9a4 4 0 0 1-4-4zm20 0C22 11.512 20 11 18 11v9a4 4 0 0 0 4-4zM6 20V10a6 6 0 1 1 12 0v10" } },
    ],
    backward_10s: [
      { tag: "ellipse", attrs: { cx: "11.66", cy: "12", fill: "currentColor", opacity: ".2", rx: "10.24", ry: "10.15" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "m3.1 3.07l-.25 1.17c-.23 1.09-.35 1.63-.08 2.04s.8.53 1.9.76l1.17.25", fill: "none" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "M2.73 16.68A10.15 10.15 0 1 0 13.87 2.1C8.4.93 4.92 4.76 3.46 6.06", fill: "none" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "m7.1 9.93l.77-.49c.68-.43 1.02-.65 1.28-.5c.26.14.26.54.26 1.34v5.62m7.63-3.5c0 2-.52 3.63-2.34 3.63s-2.33-1.62-2.33-3.63s.6-3.63 2.33-3.63c1.74 0 2.34 1.63 2.34 3.63", fill: "none" } },
    ],
    forward_10s: [
      { tag: "ellipse", attrs: { cx: "12.3", cy: "12", fill: "currentColor", opacity: ".2", rx: "10.24", ry: "10.15" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "m20.86 3.07l.25 1.17c.24 1.09.35 1.63.09 2.04c-.27.41-.82.53-1.9.76l-1.18.25", fill: "none" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "M21.23 16.68A10.15 10.15 0 1 1 10.1 2.1c5.48-1.17 8.94 2.66 10.4 3.96", fill: "none" } },
      { tag: "path", attrs: { stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "1.5", d: "m6.9 9.93l.77-.49c.68-.43 1.02-.65 1.28-.5c.25.14.25.54.25 1.34v5.62m7.64-3.5c0 2-.52 3.63-2.34 3.63s-2.33-1.62-2.33-3.63s.6-3.63 2.33-3.63c1.74 0 2.34 1.63 2.34 3.63", fill: "none" } },
    ],
    lock_off: [
      { tag: "rect", attrs: { width: "18", height: "12", x: "3", y: "10", rx: "2", fill: "none", stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "2" } },
      { tag: "path", attrs: { d: "M6 10V5a3 3 0 0 1 3-3h6a3 3 0 0 1 3 3v1", fill: "none", stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "2" } },
    ],
    lock_on: [
      { tag: "rect", attrs: { width: "18", height: "12", x: "3", y: "10", rx: "2", fill: "none", stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "2" } },
      { tag: "path", attrs: { d: "M6 6a3 3 0 0 1 3-3h6a3 3 0 0 1 3 3v4H6z", fill: "none", stroke: "currentColor", 'stroke-linecap': "round", 'stroke-linejoin': "round", 'stroke-width': "2" } },
    ],
  };

  function makeIconNode(name) {
    if (!document.createElementNS) return null;
    var paths = ICON_PATHS[name];
    var elements = ICON_ELEMENTS[name];
    if (!paths && !elements) return null;
    var ns = 'http://www.w3.org/2000/svg';
    var svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('viewBox', ICON_VIEWBOX[name] || '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('focusable', 'false');
    svg.setAttribute('class', 'ba-icon');
    var i;
    if (elements) {
      for (i = 0; i < elements.length; i++) {
        var spec = elements[i];
        var node = document.createElementNS(ns, spec.tag || 'path');
        var attrs = spec.attrs || {};
        for (var attr in attrs) {
          if (Object.prototype.hasOwnProperty.call(attrs, attr)) node.setAttribute(attr, attrs[attr]);
        }
        svg.appendChild(node);
      }
    } else {
      for (i = 0; i < paths.length; i++) {
        var p = document.createElementNS(ns, 'path');
        p.setAttribute('d', paths[i]);
        p.setAttribute('fill', 'currentColor');
        svg.appendChild(p);
      }
    }
    return svg;
  }

  function setButtonContent(btn, iconName, label) {
    if (!btn) return;
    var key = (iconName || '') + '|' + (label || '');
    if (btn.__baIconKey === key) return;
    btn.__baIconKey = key;
    while (btn.firstChild) btn.removeChild(btn.firstChild);
    var icon = iconName ? makeIconNode(iconName) : null;
    if (icon) btn.appendChild(icon);
    if (label) {
      var span = document.createElement('span');
      span.className = 'ba-btn-txt';
      span.textContent = label;
      btn.appendChild(span);
    } else if (!icon) {
      btn.textContent = iconName || '';
    }
  }

  function makeIconButton(iconName, title, cls) {
    var b = makeButton('', title, cls);
    setButtonContent(b, iconName, '');
    return b;
  }

  function buildUi(st) {
    var host = document.createElement('div');
    host.id = 'ba-media-host-' + st.id;
    host.style.cssText = 'all:initial;position:fixed;left:0;top:0;width:0;height:0;z-index:2147483640;' +
      'pointer-events:none;display:none;';
    var root = host.attachShadow ? host.attachShadow({ mode: 'closed' }) : host;
    var style = document.createElement('style');
    style.textContent = css();
    root.appendChild(style);
    var wrap = document.createElement('div');
    wrap.className = 'ba-wrap native';
    root.appendChild(wrap);

    var trigger = makeButton('\u2699', 'Player settings', 'ba-trigger');
    wrap.appendChild(trigger);

    // Compact inline strip shown on every video: Add to playlist, Download, Switch player.
    var strip = document.createElement('div');
    strip.className = 'ba-strip';
    var stripPlaylist = makeIconButton('playlist_add', 'Add to playlist', '');
    var stripDownload = makeIconButton('download', 'Download video', '');
    var stripSwitch = makeIconButton('switch', 'Switch player', '');
    strip.appendChild(stripPlaylist);
    strip.appendChild(stripDownload);
    strip.appendChild(stripSwitch);
    wrap.appendChild(strip);

    var menu = document.createElement('div');
    menu.className = 'ba-menu';
    wrap.appendChild(menu);
    var playlistsSheet = document.createElement('div');
    playlistsSheet.className = 'ba-playlists';
    wrap.appendChild(playlistsSheet);
    var captionsSheet = document.createElement('div');
    captionsSheet.className = 'ba-captions';
    wrap.appendChild(captionsSheet);
    var speedSheet = document.createElement('div');
    speedSheet.className = 'ba-speed';
    wrap.appendChild(speedSheet);

    var titlebar = document.createElement('div');
    titlebar.className = 'ba-titlebar';
    var titleText = document.createElement('div');
    titleText.className = 'ba-title';
    var lockBtn = makeIconButton('lock_off', 'Lock controls', 'ba-lock');
    titlebar.appendChild(titleText);
    titlebar.appendChild(lockBtn);
    wrap.appendChild(titlebar);
    var unlockBtn = makeIconButton('lock_on', 'Unlock controls', 'ba-unlock');
    wrap.appendChild(unlockBtn);

    var panel = document.createElement('div');
    panel.className = 'ba-panel';

    var row1 = document.createElement('div');
    row1.className = 'ba-row';
    var back10 = makeIconButton('backward_10s', 'Back 10 seconds', '');
    var play = makeButton('', 'Play', '');
    var forward10 = makeIconButton('forward_10s', 'Forward 10 seconds', '');
    var time = document.createElement('span');
    time.className = 'ba-time';
    time.textContent = '0:00 / 0:00';
    var seek = document.createElement('input');
    seek.type = 'range';
    seek.className = 'ba-seek';
    seek.min = '0';
    seek.max = '1000';
    seek.step = '1';
    seek.value = '0';
    seek.setAttribute('aria-label', 'Seek');
    row1.appendChild(back10);
    row1.appendChild(play);
    row1.appendChild(forward10);
    row1.appendChild(time);
    row1.appendChild(seek);

    var row2 = document.createElement('div');
    row2.className = 'ba-row actions';
    var mute = makeButton('', 'Mute', '');
    var vol = document.createElement('input');
    vol.type = 'range';
    vol.className = 'ba-vol';
    vol.min = '0';
    vol.max = '100';
    vol.step = '1';
    vol.value = '100';
    vol.setAttribute('aria-label', 'Volume');
    var bright = makeIconButton('brightness', 'Brightness', '');
    var brightRange = document.createElement('input');
    brightRange.type = 'range';
    brightRange.className = 'ba-bright';
    brightRange.min = '25';
    brightRange.max = '200';
    brightRange.step = '1';
    brightRange.value = '100';
    brightRange.setAttribute('aria-label', 'Brightness');
    var speed = makeButton('1\u00d7', 'Playback speed', 'wide');
    var loop = makeIconButton('repeat', 'Repeat', '');
    var pip = makeIconButton('pip', 'Picture-in-picture', '');
    var bgPlay = makeIconButton('background_play', 'Play in background', '');
    var full = makeIconButton('fullscreen', 'Fullscreen', '');
    var dl = makeIconButton('download', 'Download video', 'wide');
    var copy = makeIconButton('copy', 'Copy media link', '');
    var links = makeButton('Links', 'Show all media links on this page', 'wide');
    row2.appendChild(mute);
    row2.appendChild(vol);
    row2.appendChild(bright);
    row2.appendChild(brightRange);
    row2.appendChild(speed);
    row2.appendChild(loop);
    row2.appendChild(pip);
    row2.appendChild(bgPlay);
    row2.appendChild(full);
    row2.appendChild(dl);
    row2.appendChild(copy);
    row2.appendChild(links);

    panel.appendChild(row1);
    panel.appendChild(row2);

    var settingsEl = document.createElement('div');
    settingsEl.className = 'ba-settings';
    var setHead = document.createElement('div');
    setHead.className = 'ba-settings-head';
    var setTitle = document.createElement('div');
    setTitle.className = 'ba-settings-title';
    setTitle.textContent = 'Player settings';
    var setClose = makeButton('\u2715', 'Close settings', '');
    setHead.appendChild(setTitle);
    setHead.appendChild(setClose);
    settingsEl.appendChild(setHead);

    var modeNote = document.createElement('div');
    modeNote.className = 'ba-mode-note';
    modeNote.textContent = 'Default player (browser controls)';
    settingsEl.appendChild(modeNote);

    var modeBtn = makeButton('Use custom player', 'Switch between the default and custom player', 'ba-mode-btn');
    settingsEl.appendChild(modeBtn);

    var playLabel = document.createElement('div');
    playLabel.className = 'ba-settings-label';
    playLabel.textContent = 'Playback';
    settingsEl.appendChild(playLabel);
    var playRow = document.createElement('div');
    playRow.className = 'ba-settings-row';
    var setBack = makeIconButton('backward_10s', 'Back 10 seconds', 'wide');
    var setForward = makeIconButton('forward_10s', 'Forward 10 seconds', 'wide');
    var setSpeed = makeButton('1\u00d7', 'Playback speed', 'wide');
    var setLoop = makeButton('Repeat', 'Repeat', 'wide');
    var setPip = makeButton('PiP', 'Picture-in-picture', 'wide');
    var setBg = makeIconButton('background_play', 'Play in background', 'wide');
    var setFull = makeButton('Fullscreen', 'Fullscreen', 'wide');
    playRow.appendChild(setBack);
    playRow.appendChild(setForward);
    playRow.appendChild(setSpeed);
    playRow.appendChild(setLoop);
    playRow.appendChild(setPip);
    playRow.appendChild(setBg);
    playRow.appendChild(setFull);
    settingsEl.appendChild(playRow);

    var brightLabel = document.createElement('div');
    brightLabel.className = 'ba-settings-label';
    brightLabel.textContent = 'Brightness';
    settingsEl.appendChild(brightLabel);
    var brightSetting = document.createElement('div');
    brightSetting.className = 'ba-settings-row';
    var setBright = document.createElement('input');
    setBright.type = 'range';
    setBright.className = 'ba-bright-wide';
    setBright.min = '25';
    setBright.max = '200';
    setBright.step = '1';
    setBright.value = '100';
    setBright.setAttribute('aria-label', 'Brightness');
    var setBrightVal = document.createElement('span');
    setBrightVal.className = 'ba-speed-val';
    setBrightVal.textContent = '100%';
    brightSetting.appendChild(setBright);
    brightSetting.appendChild(setBrightVal);
    settingsEl.appendChild(brightSetting);

    var mediaLabel = document.createElement('div');
    mediaLabel.className = 'ba-settings-label';
    mediaLabel.textContent = 'Media';
    settingsEl.appendChild(mediaLabel);
    var mediaRow = document.createElement('div');
    mediaRow.className = 'ba-settings-row';
    var setDl = makeButton('Download', 'Download media', 'wide');
    var setCopy = makeButton('Copy link', 'Copy media link', 'wide');
    var setLinks = makeButton('Media links', 'Show all media links on this page', 'wide');
    mediaRow.appendChild(setDl);
    mediaRow.appendChild(setCopy);
    mediaRow.appendChild(setLinks);
    settingsEl.appendChild(mediaRow);

    var hideSection = document.createElement('div');
    hideSection.className = 'ba-hide-section';
    settingsEl.appendChild(hideSection);

    wrap.appendChild(panel);
    wrap.appendChild(settingsEl);

    var sheet = document.createElement('div');
    sheet.className = 'ba-sheet';
    wrap.appendChild(sheet);

    st.host = host;
    st.root = root;
    st.wrap = wrap;
    st.trigger = trigger;
    st.strip = strip;
    st.stripPlaylist = stripPlaylist;
    st.stripDownload = stripDownload;
    st.stripSwitch = stripSwitch;
    st.menuEl = menu;
    st.playlistsEl = playlistsSheet;
    st.captionsEl = captionsSheet;
    st.speedEl = speedSheet;
    st.titleText = titleText;
    st.lockBtn = lockBtn;
    st.unlockBtn = unlockBtn;
    st.settingsEl = settingsEl;
    st.hideSection = hideSection;
    st.modeNote = modeNote;
    st.modeBtn = modeBtn;
    st.panel = panel;
    st.back10 = back10;
    st.play = play;
    st.forward10 = forward10;
    st.time = time;
    st.seek = seek;
    st.mute = mute;
    st.vol = vol;
    st.bright = bright;
    st.brightRange = brightRange;
    st.speed = speed;
    st.loop = loop;
    st.pip = pip;
    st.bgPlay = bgPlay;
    st.full = full;
    st.dl = dl;
    st.copy = copy;
    st.links = links;
    st.setBack = setBack;
    st.setForward = setForward;
    st.setSpeed = setSpeed;
    st.setLoop = setLoop;
    st.setPip = setPip;
    st.setBg = setBg;
    st.setFull = setFull;
    st.setBright = setBright;
    st.setBrightVal = setBrightVal;
    st.setBrightLabel = brightLabel;
    st.setDl = setDl;
    st.setCopy = setCopy;
    st.setLinks = setLinks;
    st.sheetEl = sheet;

    function swallow(e) { e.stopPropagation(); }
    ['pointerdown', 'mousedown', 'touchstart', 'click', 'dblclick'].forEach(function (name) {
      panel.addEventListener(name, swallow, false);
      settingsEl.addEventListener(name, swallow, false);
    });
    ['pointerdown', 'mousedown', 'touchstart', 'dblclick'].forEach(function (name) {
      trigger.addEventListener(name, swallow, false);
    });
    sheet.addEventListener('pointerdown', swallow, false);
    sheet.addEventListener('click', swallow, false);
    [strip, menu, playlistsSheet, captionsSheet, speedSheet].forEach(function (el) {
      ['pointerdown', 'mousedown', 'touchstart', 'click', 'dblclick'].forEach(function (name) {
        el.addEventListener(name, swallow, false);
      });
    });

    trigger.addEventListener('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      toggleSettings(st);
    });
    stripPlaylist.addEventListener('click', function () { openPlaylists(st); });
    stripDownload.addEventListener('click', function () { downloadState(st); });
    stripSwitch.addEventListener('click', function () {
      setPlayerMode(st.custom ? 'native' : 'custom');
    });
    setClose.addEventListener('click', function () { closeSettings(st); });
    modeBtn.addEventListener('click', function () {
      setPlayerMode(st.custom ? 'native' : 'custom');
    });

    function togglePlay() {
      if (st.el.paused) {
        var p = st.el.play();
        if (p && p.catch) p.catch(function () { toast('Tap play on the page to start'); });
      } else {
        st.el.pause();
      }
    }
    play.addEventListener('click', function (e) { e.preventDefault(); togglePlay(); });
    back10.addEventListener('click', function () { skipBy(st, -10); });
    forward10.addEventListener('click', function () { skipBy(st, 10); });
    setBack.addEventListener('click', function () { skipBy(st, -10); });
    setForward.addEventListener('click', function () { skipBy(st, 10); });
    lockBtn.addEventListener('click', function () { toggleLocked(st); });
    unlockBtn.addEventListener('click', function () { toggleLocked(st); });
    bgPlay.addEventListener('click', function () { startBackgroundPlayback(st); });
    setBg.addEventListener('click', function () { startBackgroundPlayback(st); });

    seek.addEventListener('input', function () {
      st.seeking = true;
      var d = st.el.duration;
      if (isFinite(d) && d > 0) {
        var val = Number(seek.value) / 1000;
        try { st.el.currentTime = val * d; } catch (e) {}
        time.textContent = formatTime(val * d) + ' / ' + formatTime(d);
      }
    });
    function endSeek() { st.seeking = false; }
    seek.addEventListener('change', endSeek);
    seek.addEventListener('pointerup', endSeek);
    seek.addEventListener('touchend', endSeek);

    mute.addEventListener('click', function () {
      if (st.el.muted || st.el.volume === 0) {
        st.el.muted = false;
        if (st.el.volume === 0) st.el.volume = 0.6;
      } else {
        st.el.muted = true;
      }
      updateState(st);
    });
    vol.addEventListener('input', function () {
      var value = Number(vol.value) / 100;
      st.el.volume = Math.max(0, Math.min(1, value));
      if (value > 0) st.el.muted = false;
      updateState(st);
    });
    bright.addEventListener('click', function () {
      if (Math.abs(preferredBrightness - 100) < 0.5) setPreferredBrightness(130, true);
      else setPreferredBrightness(100, true);
      toast('Brightness ' + preferredBrightness + '%');
    });
    brightRange.addEventListener('input', function () {
      setPreferredBrightness(Number(brightRange.value), false);
    });
    brightRange.addEventListener('change', function () {
      setPreferredBrightness(Number(brightRange.value), true);
    });
    setBright.addEventListener('input', function () {
      setPreferredBrightness(Number(setBright.value), false);
    });
    setBright.addEventListener('change', function () {
      setPreferredBrightness(Number(setBright.value), true);
    });
    speed.addEventListener('click', function () { openSpeedSheet(st); });
    setSpeed.addEventListener('click', function () { openSpeedSheet(st); });
    loop.addEventListener('click', function () { cycleRepeat(); });
    setLoop.addEventListener('click', function () { cycleRepeat(); });
    pip.addEventListener('click', function () { togglePip(st); });
    setPip.addEventListener('click', function () { togglePip(st); });
    full.addEventListener('click', function () { toggleFullscreen(st); });
    setFull.addEventListener('click', function () { toggleFullscreen(st); });
    dl.addEventListener('click', function () { downloadState(st); });
    setDl.addEventListener('click', function () { downloadState(st); });
    copy.addEventListener('click', function () { copyState(st); });
    setCopy.addEventListener('click', function () { copyState(st); });
    links.addEventListener('click', function () { toggleLinksSheet(st); });
    setLinks.addEventListener('click', function () { toggleLinksSheet(st); });

    return host;
  }

  function formatSpeed(v) {
    var n = Math.round((Number(v) || 1) * 100) / 100;
    return String(n) + '\u00d7';
  }

  function openSpeedSheet(st) {
    closeExtraOverlays(st);
    renderSpeedSheet(st);
    st.wrap.classList.add('speed-open');
    mountHost(st);
    scheduleLayout();
  }

  function renderSpeedSheet(st) {
    var root = st.speedEl;
    root.textContent = '';
    sheetHeader(root, 'Playback speed', function () {
      st.wrap.classList.remove('speed-open');
    });
    var grid = document.createElement('div');
    grid.className = 'ba-speed-grid';
    st.speedChips = [];
    for (var i = 0; i < SPEEDS.length; i++) {
      (function (speed) {
        var chip = makeButton(formatSpeed(speed), 'Set speed ' + formatSpeed(speed), '');
        chip.setAttribute('data-speed', String(speed));
        chip.addEventListener('click', function () {
          setPreferredSpeed(speed);
          st.wrap.classList.remove('speed-open');
          toast('Speed ' + formatSpeed(speed));
        });
        grid.appendChild(chip);
        st.speedChips.push(chip);
      })(SPEEDS[i]);
    }
    root.appendChild(grid);
    var row = document.createElement('div');
    row.className = 'ba-speed-row';
    var label = document.createElement('span');
    label.textContent = 'Custom';
    var range = document.createElement('input');
    range.type = 'range';
    range.className = 'ba-speed-slider';
    range.min = '0.25';
    range.max = '4';
    range.step = '0.05';
    range.value = String(preferredSpeed);
    range.setAttribute('aria-label', 'Custom playback speed');
    var val = document.createElement('span');
    val.className = 'ba-speed-val';
    val.textContent = formatSpeed(preferredSpeed);
    range.addEventListener('input', function () {
      setPreferredSpeed(Number(range.value));
    });
    range.addEventListener('change', function () {
      toast('Speed ' + formatSpeed(preferredSpeed));
    });
    row.appendChild(label);
    row.appendChild(range);
    row.appendChild(val);
    root.appendChild(row);
    var note = document.createElement('div');
    note.className = 'ba-empty';
    note.textContent = 'Pick a preset or slide for any speed from 0.25\u00d7 to 4\u00d7.';
    root.appendChild(note);
    st.speedRange = range;
    st.speedVal = val;
    syncSpeedSheet(st);
  }

  function syncSpeedSheet(st) {
    var speed = Math.round(Number(preferredSpeed) * 100) / 100;
    if (st.speedChips) {
      for (var i = 0; i < st.speedChips.length; i++) {
        var b = st.speedChips[i];
        var chipSpeed = Number(b.getAttribute('data-speed'));
        b.classList.toggle('on', Math.abs(chipSpeed - speed) < 0.005);
      }
    }
    if (st.speedRange) st.speedRange.value = String(speed);
    if (st.speedVal) st.speedVal.textContent = formatSpeed(speed);
  }


  var nativePipActive = false;
  document.addEventListener('taskgecko:native-pip-state', function (e) {
    nativePipActive = !!(e && e.detail && e.detail.on);
  }, true);

  /** GeckoView Android does not support HTML PiP; ask the browser's own PiP bridge instead. */
  function askNativePip(on) {
    try {
      document.dispatchEvent(new CustomEvent('taskgecko:native-pip', { detail: { on: !!on } }));
      nativePipActive = !!on;
      return true;
    } catch (e) { return false; }
  }

  function togglePip(st) {
    var el = st.el;
    if (String(el.tagName).toLowerCase() !== 'video') return;
    if (nativePipActive) {
      askNativePip(false);
      return;
    }
    try {
      if (document.pictureInPictureElement === el) {
        if (document.exitPictureInPicture) {
          document.exitPictureInPicture().catch(function () { askNativePip(false); });
        } else askNativePip(false);
      } else if (document.pictureInPictureEnabled && el.requestPictureInPicture) {
        var p = el.requestPictureInPicture();
        if (p && p.catch) p.catch(function () {
          if (!askNativePip(true)) toast('Picture-in-picture is not available');
        });
      } else if (!askNativePip(true)) {
        toast('Picture-in-picture is not available');
      }
    } catch (e) {
      if (!askNativePip(true)) toast('Picture-in-picture is not available');
    }
  }

  function skipBy(st, seconds) {
    var el = st && st.el;
    if (!el) return;
    var d = Number(el.duration);
    var cur = Number(el.currentTime) || 0;
    var next = cur + seconds;
    if (isFinite(d) && d > 0) next = Math.max(0, Math.min(d, next));
    else next = Math.max(0, next);
    try { el.currentTime = next; } catch (e) {}
    updateState(st);
  }

  function toggleLocked(st) {
    if (!st || !st.wrap) return;
    st.locked = !st.locked;
    st.wrap.classList.toggle('locked', st.locked);
    if (st.locked) closeOverlays(st);
    updateState(st);
    toast(st.locked ? 'Controls locked' : 'Controls unlocked');
  }

  function restorePlayer(st) {
    if (!st || !st.backgroundMode) return;
    st.backgroundMode = false;
    st.wrap.classList.remove('background-mode');
    updateState(st);
    scheduleLayout();
  }

  /** Closes the custom player and keeps the media playing with the browser's background playback. */
  function startBackgroundPlayback(st) {
    if (!st || !st.el) return;
    var el = st.el;
    var wasPlaying = !el.paused && !el.ended;
    if (st.locked) {
      st.locked = false;
      st.wrap.classList.remove('locked');
    }
    closeOverlays(st);
    st.backgroundMode = true;
    st.wrap.classList.add('background-mode');
    if (st.host) st.host.style.display = 'none';
    if (st.customFs) exitCustomFs(st);
    try {
      if (document.fullscreenElement && document.exitFullscreen) {
        var p = document.exitFullscreen();
        if (p && p.catch) p.catch(function () {});
      }
    } catch (e) {}
    try {
      document.dispatchEvent(new CustomEvent('taskgecko:background-play', { detail: { on: true } }));
    } catch (e) {}
    if (!wasPlaying) {
      try {
        var playResult = el.play();
        if (playResult && playResult.catch) {
          playResult.catch(function () { toast('Tap play on the page to start'); });
        }
      } catch (e) {}
    }
    toast('Playing in background');
    updateState(st);
    scheduleLayout();
  }

  function toggleFullscreen(st) {
    if (st.custom) {
      if (st.customFs) exitCustomFs(st); else enterCustomFs(st);
      return;
    }
    var el = st.el;
    try {
      if (document.fullscreenElement === el || document.fullscreenElement) {
        if (document.exitFullscreen) document.exitFullscreen().catch(function () {});
      } else if (el.requestFullscreen) {
        var p = el.requestFullscreen();
        if (p && p.catch) p.catch(function () { toast('Fullscreen is not available'); });
      } else {
        toast('Fullscreen is not available');
      }
    } catch (e) { toast('Fullscreen is not available'); }
  }

  function closeSettings(st) {
    if (!st || !st.wrap) return;
    st.settingsOpen = false;
    st.wrap.classList.remove('settings-open');
  }

  function toggleSettings(st) {
    var open = !st.settingsOpen;
    for (var i = 0; i < states.length; i++) {
      if (states[i] !== st) {
        states[i].settingsOpen = false;
        if (states[i].wrap) states[i].wrap.classList.remove('settings-open');
      }
    }
    st.settingsOpen = open;
    st.wrap.classList.toggle('settings-open', open);
    if (open) {
      renderHideSection(st);
      if (st.sheetOpen) {
        st.sheetOpen = false;
        st.wrap.classList.remove('sheet-open');
      }
      st.wrap.classList.remove('speed-open');
      mountHost(st);
      scheduleLayout();
    }
  }

  function applyPlayerMode(st) {
    if (!st || !st.wrap) return;
    st.wrap.classList.toggle('custom', !!st.custom);
    st.wrap.classList.toggle('native', !st.custom);
    var el = st.el;
    try {
      if (st.custom) {
        el.controls = false;
        if (el.hasAttribute && el.hasAttribute('controls')) el.removeAttribute('controls');
      } else {
        el.controls = !!st.origControls;
        if (st.origControls && el.setAttribute) {
          try { el.setAttribute('controls', ''); } catch (e) {}
        } else if (el.removeAttribute) {
          try { el.removeAttribute('controls'); } catch (e) {}
        }
      }
    } catch (e) {}
    updateState(st);
    scheduleLayout();
    scheduleReport();
  }

  function applyModeEverywhere() {
    var want = preferredMode === 'custom';
    for (var i = 0; i < states.length; i++) {
      if (!!states[i].custom !== want) {
        states[i].custom = want;
        applyPlayerMode(states[i]);
      }
    }
  }

  function setPlayerMode(mode) {
    var next = mode === 'custom' ? 'custom' : 'native';
    preferredMode = next;
    savePrefs();
    for (var i = 0; i < states.length; i++) {
      states[i].custom = next === 'custom';
      applyPlayerMode(states[i]);
    }
    toast(preferredMode === 'custom' ? 'Custom player on' : 'Default player on');
  }

  function attachState(el) {
    if (!el || el.__baMediaState) return el && el.__baMediaState;
    var st = {
      id: states.length + 1,
      el: el,
      origControls: !!(el.controls || el.hasAttribute('controls')),
      origFilter: el.style ? (el.style.filter || '') : '',
      custom: preferredMode === 'custom',
      seeking: false,
      customFs: false,
      savedStyles: null,
      sheetOpen: false,
      settingsOpen: false,
      floating: false,
      locked: false,
      backgroundMode: false,
    };
    el.__baMediaState = st;
    var host = buildUi(st);
    st.host = host;
    states.push(st);
    var ownEvents = ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'durationchange',
      'volumechange', 'ratechange', 'timeupdate', 'seeking', 'seeked', 'progress'];
    for (var ev = 0; ev < ownEvents.length; ev++) {
      (function (kind) {
        try {
          el.addEventListener(kind, function () { handleMediaEvent(st, kind); }, true);
        } catch (e) {}
      })(ownEvents[ev]);
    }
    try {
      el.addEventListener('click', function () {
        if (st.backgroundMode) restorePlayer(st);
      }, true);
    } catch (e) {}
    try { el.playbackRate = preferredSpeed; } catch (e) {}
    try { el.loop = preferredRepeat !== 'off'; } catch (e) {}
    applyBrightness(st);
    applyPlayerMode(st);
    scheduleLayout();
    scheduleReport();
    return st;
  }

  function enterCustomFs(st) {
    var el = st.el;
    if (st.customFs) return;
    var props = ['position', 'top', 'right', 'bottom', 'left', 'width', 'height', 'max-width', 'max-height',
      'margin', 'padding', 'border-radius', 'background', 'z-index', 'object-fit', 'transform'];
    var saved = {};
    try {
      for (var i = 0; i < props.length; i++) {
        var p = props[i];
        saved[p] = { value: el.style.getPropertyValue(p), priority: el.style.getPropertyPriority(p) };
      }
      el.style.setProperty('position', 'fixed', 'important');
      el.style.setProperty('top', '0', 'important');
      el.style.setProperty('left', '0', 'important');
      el.style.setProperty('right', '0', 'important');
      el.style.setProperty('bottom', '0', 'important');
      el.style.setProperty('width', '100vw', 'important');
      el.style.setProperty('height', '100vh', 'important');
      el.style.setProperty('max-width', 'none', 'important');
      el.style.setProperty('max-height', 'none', 'important');
      el.style.setProperty('margin', '0', 'important');
      el.style.setProperty('padding', '0', 'important');
      el.style.setProperty('border-radius', '0', 'important');
      el.style.setProperty('background', '#000', 'important');
      el.style.setProperty('z-index', '2147483639', 'important');
      el.style.setProperty('object-fit', 'contain', 'important');
      el.style.setProperty('transform', 'none', 'important');
    } catch (e) {}
    st.savedStyles = saved;
    st.customFs = true;
    updateState(st);
    try {
      if (document.documentElement.requestFullscreen && !document.fullscreenElement) {
        var p = document.documentElement.requestFullscreen();
        if (p && p.catch) p.catch(function () {});
      }
    } catch (e) {}
    mountHost(st);
    scheduleLayout();
  }

  function exitCustomFs(st) {
    if (!st.customFs) return;
    st.customFs = false;
    var el = st.el;
    try {
      if (st.savedStyles) {
        var keys = Object.keys(st.savedStyles);
        for (var i = 0; i < keys.length; i++) {
          var k = keys[i];
          var v = st.savedStyles[k];
          if (v && v.value) el.style.setProperty(k, v.value, v.priority || '');
          else el.style.removeProperty(k);
        }
      }
    } catch (e) {}
    st.savedStyles = null;
    try {
      if (document.fullscreenElement === document.documentElement && document.exitFullscreen) {
        var p = document.exitFullscreen();
        if (p && p.catch) p.catch(function () {});
      }
    } catch (e) {}
    updateState(st);
    scheduleLayout();
  }

  function mountHost(st) {
    var parent = document.documentElement;
    try {
      var fs = document.fullscreenElement;
      // A site can put a wrapper (not the document) into fullscreen. Only children of that
      // wrapper are shown above the page, so the overlay goes inside it when needed.
      if (fs && fs !== document.documentElement && fs.tagName !== 'VIDEO' && fs.tagName !== 'AUDIO') {
        parent = fs;
      }
    } catch (e) {}
    if (!parent) return;
    if (st.host.parentNode !== parent) {
      try { parent.appendChild(st.host); } catch (e) {}
    }
  }

  function updateState(st) {
    var el = st.el;
    if (!el || !st.panel) return;
    var playing = !el.paused && !el.ended;
    setButtonContent(st.play, playing ? 'pause' : 'play', '');
    st.play.title = playing ? 'Pause' : 'Play';
    st.play.setAttribute('aria-label', st.play.title);
    var d = el.duration;
    var cur = el.currentTime || 0;
    st.time.textContent = formatTime(cur) + ' / ' + formatTime(isFinite(d) ? d : 0);
    if (!st.seeking) {
      var pct = isFinite(d) && d > 0 ? Math.max(0, Math.min(1000, Math.round(cur / d * 1000))) : 0;
      st.seek.value = String(pct);
      var buf = 0;
      try {
        if (isFinite(d) && d > 0 && el.buffered && el.buffered.length) {
          for (var bi = 0; bi < el.buffered.length; bi++) {
            if (el.buffered.start(bi) <= cur + 0.5) {
              buf = Math.max(buf, el.buffered.end(bi) / d * 100);
            }
          }
        }
      } catch (e) {}
      var playedPct = pct / 10;
      st.seek.style.background = 'linear-gradient(to right,' +
        ' #ff8a3d 0%, #ff8a3d ' + playedPct + '%,' +
        ' rgba(255,138,61,.38) ' + playedPct + '%, rgba(255,138,61,.38) ' + Math.max(buf, playedPct) + '%,' +
        ' rgba(255,255,255,.16) ' + Math.max(buf, playedPct) + '%, rgba(255,255,255,.16) 100%)';
    }
    var muted = !!(el.muted || el.volume === 0);
    setButtonContent(st.mute, muted ? 'volume_mute' : 'volume', '');
    st.mute.title = el.muted || el.volume === 0 ? 'Unmute' : 'Mute';
    st.mute.setAttribute('aria-label', st.mute.title);
    st.vol.value = String(Math.round((el.muted ? 0 : el.volume) * 100));
    var brightPct = Math.max(25, Math.min(200, Math.round(Number(preferredBrightness) || 100)));
    if (st.brightRange) st.brightRange.value = String(brightPct);
    if (st.setBright) st.setBright.value = String(brightPct);
    if (st.setBrightVal) st.setBrightVal.textContent = brightPct + '%';
    if (st.bright) {
      var brightOn = Math.abs(brightPct - 100) >= 0.5;
      st.bright.classList.toggle('on', brightOn);
      st.bright.title = brightOn ? 'Brightness ' + brightPct + '% (tap to reset)' : 'Brightness (tap for 130%)';
      st.bright.setAttribute('aria-label', st.bright.title);
    }
    var rate = Number(el.playbackRate) || 1;
    var rateText = formatSpeed(rate);
    setButtonContent(st.speed, 'speed', rateText);
    if (st.setSpeed) setButtonContent(st.setSpeed, 'speed', rateText);
    syncSpeedSheet(st);
    var repeatMode = preferredRepeat || 'off';
    var repeatOn = repeatMode !== 'off';
    st.loop.classList.toggle('on', repeatOn);
    st.loop.title = repeatTitle(repeatMode);
    st.loop.setAttribute('aria-label', st.loop.title);
    setButtonContent(st.loop, repeatIcon(repeatMode), '');
    if (st.setLoop) {
      st.setLoop.classList.toggle('on', repeatOn);
      st.setLoop.title = repeatTitle(repeatMode);
      st.setLoop.setAttribute('aria-label', st.setLoop.title);
      setButtonContent(st.setLoop, repeatIcon(repeatMode), repeatTitle(repeatMode));
    }
    var fsOn = st.custom ? st.customFs : false;
    try { if (!st.custom && document.fullscreenElement === el) fsOn = true; } catch (e) {}
    setButtonContent(st.full, fsOn ? 'fullscreen_exit' : 'fullscreen', '');
    st.full.title = fsOn ? 'Exit fullscreen' : 'Fullscreen';
    st.full.setAttribute('aria-label', st.full.title);
    if (st.lockBtn) {
      setButtonContent(st.lockBtn, st.locked ? 'lock_on' : 'lock_off', '');
      st.lockBtn.title = st.locked ? 'Unlock controls' : 'Lock controls';
      st.lockBtn.setAttribute('aria-label', st.lockBtn.title);
    }
    if (st.unlockBtn) {
      setButtonContent(st.unlockBtn, 'lock_on', '');
      st.unlockBtn.title = 'Unlock controls';
      st.unlockBtn.setAttribute('aria-label', st.unlockBtn.title);
    }
    if (st.bgPlay) {
      st.bgPlay.title = 'Play in background';
      st.bgPlay.setAttribute('aria-label', st.bgPlay.title);
    }
    var isAudio = String(el.tagName).toLowerCase() === 'audio';
    st.pip.style.display = isAudio ? 'none' : '';
    st.full.style.display = isAudio ? 'none' : '';
    if (st.bright) st.bright.style.display = isAudio ? 'none' : '';
    if (st.brightRange) st.brightRange.style.display = isAudio ? 'none' : '';
    if (st.setBrightLabel) st.setBrightLabel.style.display = isAudio ? 'none' : '';
    if (st.setBright) st.setBright.style.display = isAudio ? 'none' : '';
    if (st.setBrightVal) st.setBrightVal.style.display = isAudio ? 'none' : '';
    if (st.setPip) {
      st.setPip.style.display = isAudio ? 'none' : '';
      setButtonContent(st.setPip, 'pip', 'PiP');
    }
    if (st.setFull) {
      st.setFull.style.display = isAudio ? 'none' : '';
      setButtonContent(st.setFull, fsOn ? 'fullscreen_exit' : 'fullscreen', fsOn ? 'Exit fullscreen' : 'Fullscreen');
    }
    if (st.setFull && !isAudio) {
      st.setFull.title = fsOn ? 'Exit fullscreen' : 'Fullscreen';
      st.setFull.setAttribute('aria-label', st.setFull.title);
    }
    var title = cleanTitle(el.getAttribute('title') || el.getAttribute('aria-label') || pageTitle());
    if (st.titleText) st.titleText.textContent = title;
    st.dl.title = 'Download ' + title;
    st.dl.setAttribute('aria-label', st.dl.title);
    if (st.setDl) {
      setButtonContent(st.setDl, 'download', 'Download');
      st.setDl.title = 'Download ' + title;
      st.setDl.setAttribute('aria-label', st.setDl.title);
    }
    if (st.setCopy) setButtonContent(st.setCopy, 'copy', 'Copy link');
    if (st.modeBtn) {
      st.modeBtn.textContent = st.custom ? 'Use default player' : 'Use custom player';
    }
    if (st.modeNote) {
      st.modeNote.textContent = st.custom
        ? 'Custom player (plugin controls)'
        : 'Default player (browser controls)';
    }
    if (st.trigger) {
      st.trigger.title = st.custom ? 'Player settings (custom player)' : 'Player settings (default player)';
    }
  }

  function closeOverlays(st) {
    if (!st || !st.wrap) return;
    if (st.settingsOpen) {
      st.settingsOpen = false;
      st.wrap.classList.remove('settings-open');
    }
    if (st.sheetOpen) {
      st.sheetOpen = false;
      st.wrap.classList.remove('sheet-open');
    }
    st.wrap.classList.remove('menu-open', 'playlists-open', 'captions-open', 'speed-open');
  }

  function layoutState(st) {
    var el = st.el;
    if (!el || !el.isConnected) {
      if (st.host) st.host.style.display = 'none';
      return;
    }
    mountHost(st);
    st.host.style.display = 'none';
    if (st.backgroundMode) {
      st.floating = false;
      st.wrap.classList.remove('floating');
      return;
    }
    // A site's own fullscreen video cannot host an overlay while the video itself is the fullscreen element.
    try {
      if (document.fullscreenElement === el && !st.customFs) {
        closeOverlays(st);
        return;
      }
      if (document.pictureInPictureElement === el) {
        closeOverlays(st);
        return;
      }
    } catch (e) {}

    var r = el.getBoundingClientRect();
    var vw = window.innerWidth || document.documentElement.clientWidth || 360;
    var vh = window.innerHeight || document.documentElement.clientHeight || 640;
    var tag = String(el.tagName).toLowerCase();
    var visible = r.width >= 24 && r.height >= 24 &&
      r.bottom > -10 && r.right > -10 && r.top < vh + 10 && r.left < vw + 10;

    if (st.customFs) {
      st.floating = false;
      st.wrap.classList.remove('floating');
      st.host.style.display = 'block';
      st.host.style.left = '0px';
      st.host.style.top = '0px';
      st.host.style.width = vw + 'px';
      st.host.style.height = vh + 'px';
      st.host.style.zIndex = '2147483640';
      return;
    }

    if (!visible) {
      closeOverlays(st);
      if (st.custom && tag === 'audio' && !el.paused && !el.ended) {
        // A playing audio element with no visible controls gets a floating custom player.
        st.floating = true;
        st.wrap.classList.add('floating');
        var width = Math.min(340, Math.max(260, vw - 24));
        if (width > vw - 16) width = vw - 16;
        var h = 132;
        st.host.style.display = 'block';
        st.host.style.left = Math.max(8, vw - width - 12) + 'px';
        st.host.style.top = Math.max(8, vh - h - 16) + 'px';
        st.host.style.width = width + 'px';
        st.host.style.height = h + 'px';
        updateState(st);
        return;
      }
      st.floating = false;
      st.wrap.classList.remove('floating');
      return;
    }

    st.floating = false;
    st.wrap.classList.remove('floating');
    st.host.style.display = 'block';
    st.host.style.left = Math.max(0, Math.min(vw, r.left)) + 'px';
    st.host.style.top = Math.max(0, Math.min(vh, r.top)) + 'px';
    st.host.style.width = Math.max(0, Math.min(vw, r.width)) + 'px';
    st.host.style.height = Math.max(0, Math.min(vh, r.height)) + 'px';
  }

  function layoutAll() {
    for (var i = states.length - 1; i >= 0; i--) {
      var st = states[i];
      if (!st.el || !st.el.isConnected) {
        if (st.host && st.host.parentNode) st.host.parentNode.removeChild(st.host);
        try { delete st.el.__baMediaState; } catch (e) {}
        states.splice(i, 1);
        continue;
      }
      layoutState(st);
    }
  }

  var layoutQueued = false;
  function scheduleLayout() {
    if (layoutQueued) return;
    layoutQueued = true;
    var run = function () {
      layoutQueued = false;
      layoutAll();
    };
    if (window.requestAnimationFrame) window.requestAnimationFrame(run); else setTimeout(run, 16);
  }

  function collectPageItems() {
    var out = [];
    var seen = {};
    function add(el, rawUrl, mime) {
      var url = String(rawUrl || '').trim();
      if (!url) return;
      try { url = new URL(url, location.href).href; } catch (e) { return; }
      if (url.indexOf('javascript:') === 0) return;
      // In-page MSE blob URLs cannot be copied or downloaded; real HTTP sources come from
      // the network log and page link scan.
      if (isBlob(url) || isData(url)) return;
      if (seen[url]) return;
      seen[url] = true;
      var title = cleanTitle(el && (el.getAttribute('title') || el.getAttribute('aria-label')) || pageTitle());
      var kind = mediaKindFor(el, url, mime);
      var duration = 0;
      if (el && el.tagName && String(el.tagName).toLowerCase() !== 'source') {
        try { duration = isFinite(el.duration) && el.duration > 0 ? el.duration : 0; } catch (e) {}
      }
      if (!duration) {
        for (var si = 0; si < states.length; si++) {
          try {
            if (states[si].el && states[si].el.currentSrc === url && isFinite(states[si].el.duration)) {
              duration = states[si].el.duration;
              break;
            }
          } catch (e) {}
        }
      }
      out.push({
        url: url,
        kind: kind,
        title: title,
        mime: mime || '',
        size: 0,
        duration: duration > 0 ? duration : 0,
        source: 'page',
        pageUrl: location.href,
      });
    }
    for (var i = 0; i < states.length; i++) {
      var st = states[i];
      if (!st.el || !st.el.isConnected) continue;
      var sources = elementSources(st.el);
      for (var j = 0; j < sources.length; j++) {
        add(st.el, sources[j].url, sources[j].mime);
      }
    }
    // Also pick up media elements discovered in shadow roots that were not attached yet.
    var all = deepMedia();
    for (var k = 0; k < all.length; k++) {
      var el = all[k];
      if (!el.__baMediaState) attachState(el);
      var srcs = elementSources(el);
      for (var l = 0; l < srcs.length; l++) add(el, srcs[l].url, srcs[l].mime);
    }
    return out;
  }

  function addLinkItem(out, seen, raw, kindHint) {
    var url = String(raw || '').trim();
    if (!url) return;
    url = url.replace(/\\u0026/gi, '&').replace(/\\\//g, '/').replace(/&amp;/g, '&');
    if (url.indexOf('//') === 0) url = location.protocol + url;
    if (!/^https?:/i.test(url)) return;
    try { url = new URL(url, location.href).href; } catch (e) { return; }
    if (seen[url]) return;
    seen[url] = true;
    var kind = kindHint || mediaKindFor(null, url, '');
    if (!kind || (kind === 'video' && !MEDIA_EXT.test(url))) kind = 'link';
    var title = baseName(url) || kind;
    out.push({
      url: url,
      kind: kind,
      title: title,
      mime: /\.m3u8(?:$|[?#])/i.test(url) ? 'application/vnd.apple.mpegurl' :
        (/\.mpd(?:$|[?#])/i.test(url) ? 'application/dash+xml' : ''),
      size: 0,
      duration: 0,
      source: 'link',
      pageUrl: location.href,
    });
  }

  function collectLinks() {
    var out = [];
    var seen = {};
    var platform = socialPlatform();
    if (platform) {
      var direct = socialDirectUrls(platform);
      for (var yi = 0; yi < direct.length; yi++) {
        addLinkItem(out, seen, direct[yi].url, direct[yi].kind);
      }
      var watch = socialPageUrl(platform, 0);
      if (watch && !seen[watch]) {
        seen[watch] = true;
        out.push({
          url: watch,
          kind: 'link',
          title: platform === 'youtube' ? 'YouTube video page' :
            (platform === 'facebook' ? 'Facebook video page' : 'X / Twitter post'),
          mime: '',
          size: 0,
          duration: 0,
          source: 'link',
          pageUrl: location.href,
        });
      }
    }
    try {
      var entries = performance.getEntriesByType ? performance.getEntriesByType('resource') : [];
      for (var i = 0; i < entries.length && out.length < 80; i++) {
        var e = entries[i];
        if (!e || !e.name) continue;
        if (e.initiatorType === 'video' || e.initiatorType === 'audio' || MEDIA_EXT.test(e.name)) {
          addLinkItem(out, seen, e.name, mediaKindFor(null, e.name, e.initiatorType === 'audio' ? 'audio/' : ''));
        }
      }
    } catch (e) {}

    try {
      var nodes = document.querySelectorAll('a[href],area[href]');
      for (var a = 0; a < nodes.length && out.length < 120; a++) {
        var href = nodes[a].href || nodes[a].getAttribute('href');
        if (href && MEDIA_EXT.test(href)) addLinkItem(out, seen, href, 'link');
      }
    } catch (e) {}

    try {
      var metas = document.querySelectorAll('meta[content]');
      for (var m = 0; m < metas.length; m++) {
        var prop = String(metas[m].getAttribute('property') || metas[m].getAttribute('name') || '').toLowerCase();
        if (prop.indexOf('video') >= 0 || prop.indexOf('audio') >= 0 || prop.indexOf('player') >= 0) {
          var content = metas[m].getAttribute('content') || '';
          if (MEDIA_EXT.test(content) || /m3u8|mpd/i.test(content)) addLinkItem(out, seen, content, mediaKindFor(null, content, ''));
        }
      }
    } catch (e) {}

    try {
      var attrs = document.querySelectorAll('[data-src],[data-video],[data-video-url],[data-stream],[data-hls],[data-mp4]');
      for (var d = 0; d < attrs.length && out.length < 160; d++) {
        var names = ['data-src', 'data-video', 'data-video-url', 'data-stream', 'data-hls', 'data-mp4'];
        for (var n = 0; n < names.length; n++) {
          var val = attrs[d].getAttribute(names[n]);
          if (val && (MEDIA_EXT.test(val) || /m3u8|mpd/i.test(val))) addLinkItem(out, seen, val, mediaKindFor(null, val, ''));
        }
      }
    } catch (e) {}

    try {
      var scripts = document.querySelectorAll('script:not([src])');
      var budget = 600000;
      for (var s = 0; s < scripts.length && budget > 0 && out.length < 200; s++) {
        var text = scripts[s].textContent || '';
        if (!text || text.length > 500000) text = text.slice(0, 500000);
        if (text.length > budget) text = text.slice(0, budget);
        budget -= text.length;
        var normalized = text.replace(/\\u0026/gi, '&').replace(/\\\//g, '/');
        var re = /https?:\/\/[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|m4v|webm|mkv|mov|mp3|m4a|aac|ogg|oga|opus|wav|flac)(?:\?[^\s"'<>\\]*)?/gi;
        var match;
        var guard = 0;
        while ((match = re.exec(normalized)) && guard < 30) {
          guard++;
          addLinkItem(out, seen, match[0], mediaKindFor(null, match[0], ''));
          if (out.length >= 160) break;
        }
      }
    } catch (e) {}
    return out;
  }

  function reportNow() {
    clearTimeout(reportTimer);
    reportTimer = 0;
    try {
      var items = collectPageItems();
      var links = collectLinks();
      var p = browser.runtime.sendMessage({ op: 'media_report', items: items, links: links });
      if (p && p.catch) p.catch(function () {});
    } catch (e) {}
  }

  function scheduleReport() {
    if (reportTimer) return;
    reportTimer = setTimeout(reportNow, 450);
  }

  async function downloadBlobInPage(url, name) {
    try {
      var resp = await fetch(url);
      if (!resp.ok) return false;
      var blob = await resp.blob();
      if (!blob || !blob.size) return false;
      var obj = URL.createObjectURL(blob);
      var a = document.createElement('a');
      a.href = obj;
      a.download = name || 'media';
      a.style.display = 'none';
      (document.body || document.documentElement).appendChild(a);
      a.click();
      setTimeout(function () {
        try { a.remove(); } catch (e) {}
        try { URL.revokeObjectURL(obj); } catch (e) {}
      }, 4000);
      return true;
    } catch (e) {
      return false;
    }
  }

  function suggestDownloadName(el, url) {
    var name = baseName(url);
    var title = cleanTitle((el && (el.getAttribute('title') || el.getAttribute('aria-label'))) || pageTitle());
    if (!name) name = title || 'media';
    if (!/\.[a-z0-9]{2,6}$/i.test(name)) {
      if (isPlaylist(url)) name += /\.mpd(?:$|[?#])/i.test(url) ? '.mpd' : '.m3u8';
      else if (mediaKindFor(el, url, '') === 'audio') name += '.mp3';
      else name += '.mp4';
    }
    return name;
  }

  /** Direct HTTP media URLs, progressive YouTube formats first, never page or blob URLs. */
  function httpCandidates(st) {
    var out = [];
    var seen = {};
    var platform = socialPlatform();
    function add(url, title) {
      if (!isHttp(url) || isPlaylist(url) || seen[url]) return;
      if (platform && !/fbcdn\.net|facebook\.com|twimg\.com|googlevideo\.com|ytimg\.com|video\.twimg/i.test(url)) {
        // Skip the page/post link itself; it is not a media file.
        return;
      }
      seen[url] = true;
      out.push({ url: url, title: title || '' });
    }
    if (platform) {
      var direct = socialDirectUrls(platform);
      for (var i = 0; i < direct.length; i++) add(direct[i].url, direct[i].title);
    }
    add(bestMediaUrl(st.el));
    var links = collectLinks();
    for (var j = 0; j < links.length; j++) {
      if (links[j].kind !== 'link') add(links[j].url, links[j].title);
    }
    return out;
  }

  function downloadState(st) {
    var el = st.el;
    var candidates = httpCandidates(st);
    if (candidates.length) {
      var url = candidates[0].url;
      var name = suggestDownloadName(el, url);
      toast('Starting download...');
      var headers = {};
      var ref = socialReferer(socialPlatform(), url);
      if (ref) headers.Referer = ref;
      try {
        var p = browser.runtime.sendMessage({
          op: 'download_media', url: url, filename: name, headers: headers,
        });
        if (p && p.then) {
          p.then(function (r) {
            if (r && r.ok) toast('Download started: ' + name);
            else {
              toast('Could not download: ' + ((r && r.error) || 'unknown error'));
              toggleLinksSheet(st, true);
            }
          }, function (e) {
            toast('Could not download: ' + String(e && e.message || e));
          });
        }
      } catch (e) {
        toast('Could not start the download');
      }
      return;
    }
    var raw = bestMediaUrl(el);
    if (isBlob(raw) || isData(raw)) {
      var blobName = suggestDownloadName(el, raw);
      toast('Preparing download...');
      downloadBlobInPage(raw, blobName).then(function (ok) {
        if (ok) toast('Download started');
        else {
          toast('This is an in-page stream; use Links to find its source');
          toggleLinksSheet(st, true);
        }
      });
      return;
    }
    toast('No downloadable link found for this media');
    toggleLinksSheet(st, true);
  }

  function copyState(st) {
    var platform = socialPlatform();
    if (platform) {
      copyText(socialPageUrl(platform, st.el.currentTime)).then(function (ok) {
        toast(ok ? 'Video link copied' : 'Could not copy the link');
      });
      return;
    }
    var candidates = httpCandidates(st);
    var url = candidates.length ? candidates[0].url : bestMediaUrl(st.el);
    if (!url) url = location.href;
    copyText(url).then(function (ok) {
      toast(ok ? 'Media link copied' : 'Could not copy the link');
    });
  }

  function kindName(kind) {
    if (kind === 'audio') return 'Audio';
    if (kind === 'stream') return 'Stream';
    if (kind === 'link') return 'Link';
    return 'Video';
  }

  function renderLinksSheet(st, items, note) {
    var sheet = st.sheetEl;
    sheet.textContent = '';
    var head = document.createElement('div');
    head.className = 'ba-sheet-head';
    var title = document.createElement('div');
    title.className = 'ba-sheet-title';
    title.textContent = 'Media links on this page' + (items.length ? ' (' + items.length + ')' : '');
    var close = makeButton('\u2715', 'Close', '');
    close.addEventListener('click', function () {
      st.sheetOpen = false;
      st.wrap.classList.remove('sheet-open');
    });
    head.appendChild(title);
    head.appendChild(close);
    sheet.appendChild(head);
    if (note) {
      var n = document.createElement('div');
      n.className = 'ba-empty';
      n.textContent = note;
      sheet.appendChild(n);
    }
    if (!items.length) {
      var empty = document.createElement('div');
      empty.className = 'ba-empty';
      empty.textContent = 'Play the video or tap Scan again, then open this panel. Links found by the browser are listed here.';
      sheet.appendChild(empty);
      return;
    }
    items.slice(0, 60).forEach(function (item) {
      var row = document.createElement('div');
      row.className = 'ba-link';
      var t = document.createElement('div');
      t.className = 'ba-link-title';
      t.textContent = item.title || baseName(item.url) || kindName(item.kind);
      var u = document.createElement('div');
      u.className = 'ba-link-url';
      u.textContent = item.url;
      var meta = document.createElement('div');
      meta.className = 'ba-link-meta';
      meta.textContent = kindName(item.kind) + (item.mime ? ' \u00b7 ' + item.mime : '') +
        (item.source === 'network' ? ' \u00b7 network' : '');
      var actions = document.createElement('div');
      actions.className = 'ba-link-actions';
      var copy = makeButton('Copy', 'Copy link', 'wide');
      copy.addEventListener('click', function () {
        copyText(item.url).then(function (ok) { toast(ok ? 'Link copied' : 'Could not copy the link'); });
      });
      actions.appendChild(copy);
      var canDl = isHttp(item.url) && !isPlaylist(item.url);
      var dl = makeButton(isPlaylist(item.url) ? 'Playlist' : 'Download', 'Download this link', 'wide');
      if (!canDl) {
        dl.disabled = true;
        dl.style.opacity = '.45';
        dl.title = isPlaylist(item.url) ? 'Playlist link \u2013 copy it for a stream player' : 'This link cannot be downloaded directly';
      } else {
        dl.addEventListener('click', function () {
          toast('Starting download...');
          var filename = item.title || baseName(item.url) || 'media';
          if (!/\.[a-z0-9]{2,6}$/i.test(filename)) filename += '.mp4';
          var ref = socialReferer(socialPlatform(), item.url);
          var headers = ref ? { Referer: ref } : {};
          browser.runtime.sendMessage({
            op: 'download_media', url: item.url, filename: filename, headers: headers,
          }).then(function (r) {
            if (r && r.ok) toast('Download started');
            else toast('Could not download: ' + ((r && r.error) || 'unknown error'));
          }, function (e) {
            toast('Could not download: ' + String(e && e.message || e));
          });
        });
      }
      actions.appendChild(dl);
      row.appendChild(t);
      row.appendChild(u);
      row.appendChild(meta);
      row.appendChild(actions);
      sheet.appendChild(row);
    });
  }

  function mergeItems(lists) {
    var out = [];
    var seen = {};
    for (var i = 0; i < lists.length; i++) {
      var list = lists[i] || [];
      for (var j = 0; j < list.length; j++) {
        var it = list[j];
        if (!it || !it.url || seen[it.url]) continue;
        seen[it.url] = true;
        out.push(it);
      }
    }
    return out;
  }

  function toggleLinksSheet(st, forceOpen) {
    if (st.sheetOpen && !forceOpen) {
      st.sheetOpen = false;
      st.wrap.classList.remove('sheet-open');
      return;
    }
    if (st.settingsOpen) {
      st.settingsOpen = false;
      st.wrap.classList.remove('settings-open');
    }
    st.sheetOpen = true;
    st.wrap.classList.add('sheet-open');
    mountHost(st);
    scheduleLayout();
    var local = mergeItems([collectPageItems(), collectLinks()]);
    renderLinksSheet(st, local, 'Looking for more links...');
    try {
      var p = browser.runtime.sendMessage({ op: 'media_list' });
      if (p && p.then) {
        p.then(function (r) {
          if (!st.sheetOpen) return;
          var items = (r && r.items && r.items.length) ? r.items : local;
          renderLinksSheet(st, items);
        }, function () {
          if (st.sheetOpen) renderLinksSheet(st, local);
        });
      }
    } catch (e) {}
  }

  function scheduleScan() {
    if (scanTimer) return;
    scanTimer = setTimeout(function () {
      scanTimer = 0;
      scanNow();
    }, 300);
  }

  function scanNow() {
    var all = deepMedia();
    var added = false;
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      if (!el.__baMediaState) {
        attachState(el);
        added = true;
      } else if (el.__baMediaState && el.__baMediaState.custom) {
        // In custom mode the plugin's player stays in charge even if the site puts controls back.
        // In the default mode the browser's own controls are left untouched.
        if (el.controls) { try { el.controls = false; } catch (e) {} }
        if (el.hasAttribute && el.hasAttribute('controls')) {
          try { el.removeAttribute('controls'); } catch (e) {}
        }
      }
    }
    if (added) scheduleReport();
    scheduleLayout();
  }

  function handleMediaEvent(st, type) {
    var el = st.el;
    if (!el) return;
    if (type === 'play') {
      try { el.playbackRate = preferredSpeed; } catch (x) {}
      try { el.loop = preferredRepeat !== 'off'; } catch (x) {}
      updateState(st);
      scheduleLayout();
      scheduleReport();
    } else if (type === 'loadedmetadata' || type === 'durationchange') {
      updateState(st);
      scheduleLayout();
      scheduleReport();
    } else if (type === 'volumechange' || type === 'ratechange' || type === 'seeking' || type === 'seeked') {
      updateState(st);
    } else if (type === 'timeupdate') {
      updateState(st);
    } else if (type === 'playing' || type === 'pause' || type === 'ended') {
      updateState(st);
      scheduleLayout();
    }
  }

  function onMediaEvent(e) {
    var el = e.target;
    if (!el || !el.tagName) return;
    var tag = String(el.tagName).toLowerCase();
    if (tag !== 'video' && tag !== 'audio') return;
    // Media events do not leave a shadow root, so each element also has its own listeners.
    if (el.__baMediaState) return;
    var st = attachState(el);
    handleMediaEvent(st, e.type);
  }

  function bgPlaylist(op, extra) {
    var msg = Object.assign({ op: op }, extra || {});
    try {
      var p = browser.runtime.sendMessage(msg);
      if (p && p.then) return p;
    } catch (e) {}
    return Promise.resolve({ ok: false, playlists: [] });
  }

  function videoLinkFor(st) {
    var platform = socialPlatform();
    if (platform) return socialPageUrl(platform, st.el.currentTime);
    return bestMediaUrl(st.el) || location.href;
  }

  function videoTitleFor(st) {
    return cleanTitle(st.el.getAttribute('title') || st.el.getAttribute('aria-label') || pageTitle());
  }

  function closeExtraOverlays(st) {
    st.wrap.classList.remove('menu-open', 'playlists-open', 'captions-open', 'speed-open');
    closeSettings(st);
    if (st.sheetOpen) {
      st.sheetOpen = false;
      st.wrap.classList.remove('sheet-open');
    }
  }

  function sheetHeader(root, title, onClose) {
    var head = document.createElement('div');
    head.className = 'ba-sheet-head';
    var t = document.createElement('div');
    t.className = 'ba-sheet-title';
    t.textContent = title;
    head.appendChild(t);
    head.appendChild(makeButton('\u2715', 'Close', ''));
    head.lastChild.addEventListener('click', onClose);
    root.appendChild(head);
  }

  function showMenu(st) {
    closeExtraOverlays(st);
    var menu = st.menuEl;
    menu.textContent = '';
    sheetHeader(menu, 'Video options', function () { st.wrap.classList.remove('menu-open'); });
    var rows = [
      ['\ud83d\udccb Copy link', function () {
        copyText(videoLinkFor(st)).then(function (ok) { toast(ok ? 'Video link copied' : 'Could not copy the link'); });
        st.wrap.classList.remove('menu-open');
      }],
      ['\u26a1 Copy title', function () {
        copyText(videoTitleFor(st)).then(function (ok) { toast(ok ? 'Title copied' : 'Could not copy the title'); });
        st.wrap.classList.remove('menu-open');
      }],
      ['\ud83d\udcdd Get captions', function () { requestCaptions(st); }],
      ['\u2630+ Add to playlist', function () { openPlaylists(st); }],
      ['\u2699 Player settings', function () { toggleSettings(st); }],
    ];
    rows.forEach(function (r) {
      var b = makeButton(r[0], '', 'ba-menu-btn');
      b.addEventListener('click', r[1]);
      menu.appendChild(b);
    });
    st.wrap.classList.add('menu-open');
    mountHost(st);
    scheduleLayout();
  }

  function formatCaptionTime(sec) {
    var s = Math.max(0, Math.floor(Number(sec) || 0));
    var m = Math.floor(s / 60);
    var r = s % 60;
    return (m < 10 ? '0' : '') + m + ':' + (r < 10 ? '0' : '') + r;
  }

  function renderCaptions(st, d) {
    var cap = st.captionsEl;
    cap.textContent = '';
    sheetHeader(cap, 'Captions' + (d.lang ? ' (' + d.lang + ')' : ''), function () {
      st.wrap.classList.remove('captions-open');
    });
    if (!d.ok || !d.text) {
      var msg = document.createElement('div');
      msg.className = 'ba-empty';
      msg.textContent = d.msg || 'No captions are available for this video.';
      cap.appendChild(msg);
      return;
    }
    var lines = String(d.text).split('\n');
    var copyAll = makeButton('\ud83d\udccb Copy transcript', 'Copy all captions', 'wide');
    copyAll.addEventListener('click', function () {
      copyText(lines.map(function (l) { return l.replace(/^\d\d:\d\d\s*/, ''); }).join(' '))
        .then(function (ok) { toast(ok ? 'Captions copied' : 'Could not copy captions'); });
    });
    cap.appendChild(copyAll);
    if (d.source) {
      var src = document.createElement('div');
      src.className = 'ba-empty';
      src.textContent = d.source;
      cap.appendChild(src);
    }
    lines.forEach(function (line) {
      var row = document.createElement('div');
      row.className = 'ba-caption-line';
      var m = /^(\d\d:\d\d)\s*(.*)$/.exec(line);
      if (m) {
        var ts = document.createElement('span');
        ts.className = 'ba-caption-time';
        ts.textContent = m[1];
        row.appendChild(ts);
        row.appendChild(document.createTextNode(m[2]));
      } else {
        row.textContent = line;
      }
      cap.appendChild(row);
    });
  }

  function requestCaptions(st) {
    closeExtraOverlays(st);
    var cap = st.captionsEl;
    cap.textContent = '';
    sheetHeader(cap, 'Captions', function () { st.wrap.classList.remove('captions-open'); });
    var wait = document.createElement('div');
    wait.className = 'ba-empty';
    wait.textContent = 'Loading captions...';
    cap.appendChild(wait);
    st.wrap.classList.add('captions-open');
    mountHost(st);
    scheduleLayout();
    var requestId = String(Date.now()) + '-' + Math.random();
    var done = false;
    function onResult(e) {
      var d = e && e.detail;
      if (!d || d.requestId !== requestId) return;
      done = true;
      document.removeEventListener('taskgecko:caption-result', onResult, true);
      renderCaptions(st, d);
    }
    document.addEventListener('taskgecko:caption-result', onResult, true);
    try {
      document.dispatchEvent(new CustomEvent('taskgecko:get-captions', { detail: { requestId: requestId } }));
    } catch (e) {
      done = true;
      renderCaptions(st, { ok: false, msg: 'Captions are not available here.' });
      return;
    }
    setTimeout(function () {
      if (done) return;
      done = true;
      document.removeEventListener('taskgecko:caption-result', onResult, true);
      renderCaptions(st, { ok: false, msg: 'Getting captions took too long. Try again.' });
    }, 25000);
  }

  function openPlaylists(st, selected) {
    closeExtraOverlays(st);
    st.wrap.classList.add('playlists-open');
    mountHost(st);
    scheduleLayout();
    renderPlaylists(st, [], selected, true);
    bgPlaylist('playlist_list').then(function (r) {
      if (!st.wrap.classList.contains('playlists-open')) return;
      renderPlaylists(st, (r && r.playlists) || [], selected);
    });
  }

  function renderPlaylists(st, playlists, selected, loading) {
    var root = st.playlistsEl;
    root.textContent = '';
    sheetHeader(root, 'Playlists', function () { st.wrap.classList.remove('playlists-open'); });
    var create = document.createElement('div');
    create.className = 'ba-settings-row';
    var input = document.createElement('input');
    input.className = 'ba-input ba-grow';
    input.placeholder = 'New playlist name';
    var addBtn = makeButton('Create', 'Create a playlist', 'wide');
    function createList() {
      var n = String(input.value || '').trim().slice(0, 60);
      if (!n) return;
      bgPlaylist('playlist_create', { name: n }).then(function (r) {
        if (r && r.ok) { toast('Created ' + n); renderPlaylists(st, r.playlists || [], r.createdId || n); }
      });
    }
    addBtn.addEventListener('click', createList);
    input.addEventListener('keydown', function (e) { if (e.key === 'Enter') createList(); });
    create.appendChild(input);
    create.appendChild(addBtn);
    root.appendChild(create);
    if (loading) {
      var wait = document.createElement('div');
      wait.className = 'ba-empty';
      wait.textContent = 'Loading playlists...';
      root.appendChild(wait);
      return;
    }
    if (!playlists.length) {
      var empty = document.createElement('div');
      empty.className = 'ba-empty';
      empty.textContent = 'No playlists yet. Create one above, then add this video to it.';
      root.appendChild(empty);
      return;
    }
    playlists.forEach(function (pl) {
      var row = document.createElement('div');
      row.className = 'ba-playlist-row';
      var name = document.createElement('span');
      name.className = 'ba-grow';
      name.textContent = pl.name + ' (' + (pl.items || []).length + ')';
      row.appendChild(name);
      var add = makeButton('+ Add video', 'Add this video', 'wide');
      add.addEventListener('click', function () {
        bgPlaylist('playlist_add', {
          playlistId: pl.id,
          item: {
            url: videoLinkFor(st),
            title: videoTitleFor(st),
            pageUrl: location.href,
            time: Math.floor(st.el.currentTime || 0),
          },
        }).then(function (r) {
          toast(r && r.added ? 'Added to ' + pl.name : 'Already in ' + pl.name);
          if (r && r.playlists) renderPlaylists(st, r.playlists, pl.id);
        });
      });
      var show = makeButton('Open', 'Show items', 'wide');
      show.addEventListener('click', function () {
        renderPlaylists(st, playlists, selected === pl.id ? '' : pl.id);
      });
      row.appendChild(add);
      row.appendChild(show);
      root.appendChild(row);
      if (selected === pl.id) {
        (pl.items || []).forEach(function (item) {
          var ir = document.createElement('div');
          ir.className = 'ba-playlist-row';
          var it = document.createElement('span');
          it.className = 'ba-grow';
          it.textContent = item.title || item.url;
          ir.appendChild(it);
          var open = makeButton('Open', 'Open saved link', 'wide');
          open.addEventListener('click', function () { browser.tabs.create({ url: item.url }); });
          var rem = makeButton('\u2715', 'Remove from playlist', '');
          rem.addEventListener('click', function () {
            bgPlaylist('playlist_remove', { playlistId: pl.id, url: item.url }).then(function (r) {
              if (r && r.playlists) renderPlaylists(st, r.playlists, pl.id);
            });
          });
          ir.appendChild(open);
          ir.appendChild(rem);
          root.appendChild(ir);
        });
      }
    });
  }

  function init() {
    loadPrefs();
    loadHidePrefs();
    renderHideAll();
    var events = ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'durationchange',
      'volumechange', 'ratechange', 'timeupdate', 'seeking', 'seeked', 'progress'];
    for (var i = 0; i < events.length; i++) {
      document.addEventListener(events[i], onMediaEvent, true);
    }
    window.addEventListener('scroll', scheduleLayout, true);
    window.addEventListener('resize', scheduleLayout, true);
    window.addEventListener('focus', function () {
      for (var i = 0; i < states.length; i++) {
        if (states[i].backgroundMode) restorePlayer(states[i]);
      }
    }, true);
    document.addEventListener('fullscreenchange', function () {
      for (var i = 0; i < states.length; i++) {
        var st = states[i];
        if (st.customFs && !document.fullscreenElement) {
          // The user left fullscreen through the system back gesture.
          exitCustomFs(st);
        }
      }
      scheduleLayout();
    });
    document.addEventListener('keydown', function (e) {
      if (e.key !== 'Escape') return;
      for (var i = 0; i < states.length; i++) {
        if (states[i].customFs) exitCustomFs(states[i]);
        if (states[i].sheetOpen) {
          states[i].sheetOpen = false;
          states[i].wrap.classList.remove('sheet-open');
        }
        if (states[i].settingsOpen) {
          states[i].settingsOpen = false;
          states[i].wrap.classList.remove('settings-open');
        }
        states[i].wrap.classList.remove('menu-open', 'playlists-open', 'captions-open', 'speed-open');
      }
    }, true);

    // Long press on a video opens the compact options menu (Copy link, Copy title, Get captions).
    var lpTimer = 0;
    var lpPoint = null;
    var lpState = null;
    function videoFromTarget(target) {
      var t = target;
      for (var d = 0; t && d < 6; d++) {
        if (String(t.tagName || '').toLowerCase() === 'video') return t;
        var sr = shadowRootOf(t);
        if (sr && sr.querySelector) {
          var inside = sr.querySelector('video');
          if (inside) return inside;
        }
        t = t.parentNode || t.host || null;
      }
      return null;
    }
    function cancelLongPress() {
      clearTimeout(lpTimer);
      lpTimer = 0;
      lpPoint = null;
      lpState = null;
    }
    document.addEventListener('pointerdown', function (e) {
      if (e.button && e.button !== 0) return;
      var v = videoFromTarget(e.target);
      if (!v) return;
      cancelLongPress();
      lpPoint = { x: e.clientX, y: e.clientY };
      lpState = v.__baMediaState || attachState(v);
      lpTimer = setTimeout(function () {
        var st = lpState;
        cancelLongPress();
        if (st && st.el.isConnected) showMenu(st);
      }, 550);
    }, true);
    document.addEventListener('pointermove', function (e) {
      if (lpPoint && Math.abs(e.clientX - lpPoint.x) + Math.abs(e.clientY - lpPoint.y) > 12) cancelLongPress();
    }, true);
    document.addEventListener('pointerup', cancelLongPress, true);
    document.addEventListener('pointercancel', cancelLongPress, true);
    window.addEventListener('scroll', cancelLongPress, true);
    document.addEventListener('contextmenu', function (e) {
      for (var i = 0; i < states.length; i++) {
        if (states[i].wrap && states[i].wrap.classList.contains('menu-open')) {
          e.preventDefault();
          return;
        }
      }
    }, true);

    try {
      new MutationObserver(function () { scheduleScan(); }).observe(document.documentElement, {
        childList: true, subtree: true, attributes: true, attributeFilter: ['controls', 'src'],
      });
    } catch (e) {}

    try {
      browser.runtime.onMessage.addListener(function (msg) {
        if (!msg || msg.op !== 'media_scan') return undefined;
        scanNow();
        var items = collectPageItems();
        var links = collectLinks();
        return Promise.resolve({ items: items, links: links });
      });
    } catch (e) {}

    scanNow();
    reportNow();
    setInterval(function () {
      layoutAll();
    }, 800);
    setInterval(function () {
      // Pick up players that appear without DOM mutations (for example inside canvases/frames).
      var all = deepMedia();
      for (var j = 0; j < all.length; j++) {
        if (!all[j].__baMediaState) { scanNow(); break; }
      }
    }, 4000);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init, { once: true });
  } else {
    init();
  }
})();
