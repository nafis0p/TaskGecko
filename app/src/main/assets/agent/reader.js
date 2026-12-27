// Reader mode: shows a clean copy of the main article of the page in a fixed, isolated overlay.
// The original page is left untouched underneath, so leaving reader mode puts it back exactly as
// it was (including scroll position). It runs before content.js and offers window.__readerInit.

window.__readerInit = function (env) {
  var port = env.port;
  var isTop = env.isTop;
  var clean = env.clean;

  var host = null;
  var active = false;
  var lastTop = true;

  var BAD = /(^|[\s_-])(ad|ads|advert|banner|comment|comments|footer|header|menu|nav|newsletter|promo|related|share|sidebar|social|sponsor|subscribe|widget|popup|cookie|modal|toolbar)([\s_-]|$)/i;
  var GOOD = /article|main|content|post|story|entry|body|text/i;

  function notify() {
    if (!isTop) return;
    try {
      port.postMessage({ type: 'reader', active: active, top: active ? lastTop : true });
    } catch (e) {}
  }

  function notifyTop() {
    if (!isTop || !active) return;
    try { port.postMessage({ type: 'readerscroll', top: lastTop }); } catch (e) {}
  }

  var scanTimedOut = false;
  var lastAvailable = null;

  function textOf(el, fast) {
    var raw = '';
    try {
      raw = fast ? (el.textContent || '') : (el.innerText || el.textContent || '');
    } catch (e) {
      try { raw = el.textContent || ''; } catch (x) {}
    }
    if (raw.length > 200000) raw = raw.slice(0, 200000);
    return clean(raw, 200000);
  }

  // Length of the text under el without allocating a giant string or forcing layout. It stops at
  // cap characters and at deadline (if given), so scanning hundreds of candidates stays bounded.
  function fastLen(el, cap, deadline) {
    if (!el) return 0;
    var total = 0;
    var seen = 0;
    var stack = [el];
    try {
      while (stack.length && total < cap) {
        if (deadline && (seen & 63) === 0 && Date.now() >= deadline) {
          scanTimedOut = true;
          break;
        }
        seen++;
        var n = stack.pop();
        if (!n) continue;
        if (n.nodeType === 3) {
          total += (n.nodeValue || '').length;
          continue;
        }
        if (n.nodeType !== 1 && n.nodeType !== 11) continue;
        var tag = String(n.tagName || '').toUpperCase();
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'TEMPLATE') continue;
        var sr = null;
        try { sr = n.openOrClosedShadowRoot || n.shadowRoot || null; } catch (e) {}
        if (sr) stack.push(sr);
        var kids = n.childNodes || [];
        for (var i = kids.length - 1; i >= 0; i--) stack.push(kids[i]);
      }
    } catch (e) {}
    return Math.min(total, cap);
  }

  function linkDensity(el, textLen, fast, deadline) {
    if (textLen <= 0) return 0;
    var links = el.querySelectorAll ? el.querySelectorAll('a') : [];
    var n = 0;
    for (var i = 0; i < links.length && i < 400; i++) {
      if (deadline && (i & 15) === 0 && Date.now() >= deadline) {
        scanTimedOut = true;
        break;
      }
      n += fast ? fastLen(links[i], textLen, deadline) : (links[i].innerText || links[i].textContent || '').length;
    }
    return Math.min(1, n / textLen);
  }

  function scoreOf(el, textLen, fast, deadline) {
    var links = linkDensity(el, textLen, fast, deadline);
    var ps = el.querySelectorAll ? el.querySelectorAll('p').length : 0;
    var score = textLen * (1 - Math.min(0.85, links)) + Math.min(ps, 80) * 90;
    var hay = String(el.className || '') + ' ' + String(el.id || '') + ' ' + String(el.getAttribute('role') || '');
    if (GOOD.test(hay)) score *= 1.35;
    if (BAD.test(hay)) score *= 0.35;
    var tag = String(el.tagName || '').toLowerCase();
    if (tag === 'article') score *= 1.2;
    if (tag === 'main' || el.getAttribute('role') === 'main') score *= 1.1;
    return score;
  }

  // deadline (ms timestamp, optional) keeps the scan from blocking the page's main thread.
  function pickCandidate(deadline, fast) {
    scanTimedOut = false;
    function expired() {
      if (deadline && Date.now() >= deadline) {
        scanTimedOut = true;
        return true;
      }
      return false;
    }
    var preferred = document.querySelectorAll(
      'article, main, [role="main"], [role="article"], [itemprop="articleBody"], ' +
      '.post-content, .entry-content, .article-content, .article-body, .story-body, .content-body, ' +
      '.post-body, .entry-body, .story-content'
    );
    var best = null;
    var bestScore = 0;
    function consider(el, len) {
      if (!el || el === document.body || el === document.documentElement) return;
      if (len == null) len = fast ? fastLen(el, 200000, deadline) : textOf(el).length;
      if (len < 160) return;
      var score = scoreOf(el, len, fast, deadline);
      if (score > bestScore) {
        bestScore = score;
        best = el;
      }
    }
    for (var i = 0; i < preferred.length; i++) {
      if (expired()) return best;
      consider(preferred[i]);
    }
    if (best) return best;

    // No obvious article container: try the largest readable section/div, avoiding link lists.
    var all = document.querySelectorAll('article, main, section, div');
    var limit = Math.min(all.length, fast ? 350 : 500);
    for (var j = 0; j < limit; j++) {
      if (expired()) return best;
      var el = all[j];
      var len = fast ? fastLen(el, 200000, deadline) : textOf(el).length;
      if (len < 300 || len > 120000) continue;
      if (linkDensity(el, len, fast, deadline) > 0.45) continue;
      consider(el, len);
    }
    return best;
  }

  function flushLazyImages(clone) {
    var imgs = clone.querySelectorAll('img');
    var LAZY = ['data-src', 'data-lazy-src', 'data-original', 'data-url', 'data-image', 'data-lazyload'];
    for (var i = 0; i < imgs.length; i++) {
      var img = imgs[i];
      var src = img.getAttribute('src') || '';
      if (!src || /^data:image\/(gif|svg)/i.test(src) || /^about:blank/i.test(src)) {
        for (var k = 0; k < LAZY.length; k++) {
          var candidate = img.getAttribute(LAZY[k]);
          if (candidate) {
            img.setAttribute('src', candidate);
            break;
          }
        }
      }
      var lazySet = img.getAttribute('data-srcset') || img.getAttribute('data-lazy-srcset');
      if (lazySet && !img.getAttribute('srcset')) img.setAttribute('srcset', lazySet);
    }
  }

  var KEEP_ATTRS = {
    a: ['href', 'title'],
    img: ['src', 'srcset', 'sizes', 'alt', 'title'],
    video: ['src', 'poster', 'controls', 'width', 'height'],
    audio: ['src', 'controls'],
    source: ['src', 'srcset', 'type', 'media'],
    track: ['src', 'kind', 'srclang', 'label', 'default'],
    td: ['colspan', 'rowspan'],
    th: ['colspan', 'rowspan', 'scope'],
  };

  function sanitize(clone) {
    var kill = clone.querySelectorAll(
      'script, style, noscript, template, form, button, input, select, textarea, svg, canvas, ' +
      'nav, aside, footer, header, iframe, frame, object, embed, dialog, [aria-hidden="true"], [hidden]'
    );
    for (var i = kill.length - 1; i >= 0; i--) {
      var k = kill[i];
      if (k.parentNode) k.parentNode.removeChild(k);
    }

    flushLazyImages(clone);

    var all = clone.querySelectorAll('*');
    for (var j = all.length - 1; j >= 0; j--) {
      var el = all[j];
      var tag = el.tagName.toLowerCase();
      var keep = KEEP_ATTRS[tag] || [];
      var attrs = Array.prototype.slice.call(el.attributes || []);
      for (var a = 0; a < attrs.length; a++) {
        var name = String(attrs[a].name || '').toLowerCase();
        if (keep.indexOf(name) < 0) el.removeAttribute(attrs[a].name);
      }
      if (tag === 'a') {
        var href = el.getAttribute('href') || '';
        if (/^\s*javascript:/i.test(href)) el.removeAttribute('href');
      }
      if (tag === 'img') el.setAttribute('loading', 'eager');
      if (tag === 'video') el.setAttribute('controls', '');
      if (tag === 'a' && el.getAttribute('href')) {
        // Links stay in this tab so reader mode does not spawn popup windows.
        el.setAttribute('target', '_self');
      }
    }

    // If the content already starts with the page title, do not show it twice.
    var firstH1 = clone.querySelector('h1');
    if (firstH1 && clean(firstH1.textContent || '', 200000)) {
      var h1 = clean(firstH1.textContent || '', 200000).toLowerCase();
      var title = clean(document.title || '', 200000).toLowerCase();
      if (title && (h1 === title || title.indexOf(h1) >= 0 || h1.indexOf(title) >= 0)) {
        if (firstH1.parentNode) firstH1.parentNode.removeChild(firstH1);
      }
    }
    return clone;
  }

  var CSS = [
    '*{box-sizing:border-box}',
    '.page{height:100%;overflow-y:auto;-webkit-overflow-scrolling:touch;background:#fbfaf7;color:#1c1b18;font-family:Georgia,"Times New Roman",serif;font-size:18px;line-height:1.7}',
    '.bar{position:sticky;top:0;z-index:2;display:flex;align-items:center;gap:10px;padding:8px 14px;background:rgba(251,250,247,.94);border-bottom:1px solid #e6e2d8;font:13px system-ui,-apple-system,sans-serif;color:#5f5b52}',
    '.badge{flex:1;font-weight:600;letter-spacing:.02em}',
    '.bar button{all:unset;cursor:pointer;padding:6px 12px;border-radius:16px;background:#efeade;color:#2b2924;font:600 13px system-ui,-apple-system,sans-serif}',
    'article{max-width:720px;margin:0 auto;padding:28px 20px 90px}',
    'h1.title{font:700 1.9rem/1.25 Georgia,"Times New Roman",serif;margin:0 0 8px;letter-spacing:-.01em;color:#14130f}',
    '.meta{font:13px system-ui,-apple-system,sans-serif;color:#6b675e;margin:0 0 24px}',
    'p{font-size:1.12rem;margin:0 0 1.05em}',
    'h2,h3,h4{line-height:1.3;margin:1.4em 0 .55em;color:#14130f}',
    'a{color:#1758a6;text-decoration:underline;text-underline-offset:.12em}',
    'img,video{max-width:100%;height:auto;display:block;margin:1.2em auto;border-radius:8px}',
    'figure{margin:1.2em 0}',
    'figcaption{font:13px system-ui,sans-serif;color:#6b675e;text-align:center;margin-top:6px}',
    'blockquote{margin:1.2em 0;padding:2px 0 2px 18px;border-left:3px solid #c9c2b2;color:#454138}',
    'pre{overflow-x:auto;padding:14px;border-radius:8px;background:#f0ece2;font:14px/1.5 ui-monospace,Menlo,monospace;white-space:pre-wrap}',
    'code{font:0.9em ui-monospace,Menlo,monospace;background:#f0ece2;padding:1px 4px;border-radius:4px}',
    'pre code{background:transparent;padding:0}',
    'table{display:block;max-width:100%;overflow-x:auto;border-collapse:collapse}',
    'ul,ol{padding-left:1.4em}',
    'hr{border:0;border-top:1px solid #e2ddd0;margin:2em 0}',
    '@media (prefers-color-scheme:dark){',
    '.page{background:#161513;color:#e9e5dc}',
    '.bar{background:rgba(22,21,19,.94);border-color:#302e29;color:#a8a294}',
    '.bar button{background:#2c2a25;color:#f1ede3}',
    'h1.title,h2,h3,h4{color:#f6f2e9}',
    '.meta,figcaption{color:#a8a294}',
    'a{color:#8bb8f5}',
    'blockquote{border-color:#4a463e;color:#c8c2b5}',
    'pre,code{background:#24221e}',
    'hr{border-color:#302e29}',
    '}',
  ].join('\n');

  function enable() {
    if (!isTop) return { ok: false, msg: 'Reader mode only works on the page itself.' };
    if (active && host) return { ok: true, active: true, top: lastTop };
    // A bounded quick scan keeps tapping Reader mode responsive even on very large pages.
    var candidate = pickCandidate(Date.now() + 600, true);
    if (!candidate) {
      return { ok: false, msg: 'No readable article found on this page.' };
    }
    var content = sanitize(candidate.cloneNode(true));
    var text = clean(content.textContent || '', 200000);
    if (text.length < 120) {
      return { ok: false, msg: 'No readable article found on this page.' };
    }

    host = document.createElement('div');
    host.id = 'browser-agent-reader';
    host.style.cssText = 'all:initial;position:fixed;inset:0;z-index:2147483645;display:block;';
    var root = host.attachShadow({ mode: 'closed' });

    var style = document.createElement('style');
    style.textContent = CSS;
    root.appendChild(style);

    var page = document.createElement('div');
    page.className = 'page';
    // The article scrolls inside this overlay, not the original page. Tell the app when it
    // reaches the top so pull to refresh only starts there and never steals a scroll-up.
    page.addEventListener('scroll', function () {
      var top = page.scrollTop <= 2;
      if (top !== lastTop) {
        lastTop = top;
        notifyTop();
      }
    }, { passive: true });
    lastTop = true;

    var bar = document.createElement('div');
    bar.className = 'bar';
    var badge = document.createElement('span');
    badge.className = 'badge';
    badge.textContent = 'Reader mode';
    bar.appendChild(badge);
    var exit = document.createElement('button');
    exit.type = 'button';
    exit.textContent = 'Exit reader';
    exit.addEventListener('click', function (e) {
      e.preventDefault();
      setReader(false);
    });
    bar.appendChild(exit);
    page.appendChild(bar);

    var article = document.createElement('article');
    var titleEl = document.createElement('h1');
    titleEl.className = 'title';
    titleEl.textContent = clean(document.title || '', 300) || 'Untitled article';
    article.appendChild(titleEl);

    var meta = document.createElement('p');
    meta.className = 'meta';
    var site = location.hostname.replace(/^www\./, '');
    meta.textContent = site ? 'From ' + site : '';
    if (meta.textContent) article.appendChild(meta);

    article.appendChild(content);
    page.appendChild(article);
    root.appendChild(page);

    document.documentElement.appendChild(host);
    active = true;
    lastTop = true;
    notify();
    return { ok: true, active: true, top: true };
  }

  function disable() {
    if (host && host.parentNode) host.parentNode.removeChild(host);
    host = null;
    active = false;
    lastTop = true;
    notify();
    return { ok: true, active: false, top: true };
  }

  function setReader(on) {
    try {
      return on ? enable() : disable();
    } catch (e) {
      return { ok: false, msg: String(e && e.message ? e.message : e) };
    }
  }

  // Tells the app whether Reader mode can show a clean article here. The app shows the Reader
  // icon in the address bar only when there is something to read on this page. The scan is capped
  // in time and avoids innerText (which forces layout), so checking never stalls the page.
  function isAvailable() {
    if (!isTop) return false;
    if (active) return true;
    try {
      var candidate = pickCandidate(Date.now() + 70, true);
      if (!candidate) {
        if (scanTimedOut && lastAvailable !== null) return lastAvailable;
        return false;
      }
      return textOf(candidate, true).length >= 120;
    } catch (e) {
      return false;
    }
  }

  var lastUrl = '';
  var lastCheck = 0;
  var pendingTimer = 0;
  var pendingIdle = 0;
  var pendingForce = false;

  function executeReport() {
    pendingTimer = 0;
    pendingIdle = 0;
    if (!isTop) return;
    var force = pendingForce;
    pendingForce = false;
    var url = location.href;
    if (url !== lastUrl) {
      lastUrl = url;
      lastAvailable = null;
      lastCheck = 0;
    }
    var now = Date.now();
    if (!force && now - lastCheck < 2500) return;
    lastCheck = now;
    var available = isAvailable();
    if (force || available !== lastAvailable) {
      lastAvailable = available;
      try {
        port.postMessage({ type: 'reader_available', available: available });
      } catch (e) {}
    }
  }

  function reportAvailability(force) {
    if (!isTop) return;
    if (force) pendingForce = true;
    if (pendingTimer || pendingIdle) return;
    var urlChanged = location.href !== lastUrl;
    if (!pendingForce && !urlChanged && Date.now() - lastCheck < 2500) return;
    var delay = (pendingForce || urlChanged) ? 120 : 500;
    pendingTimer = setTimeout(function () {
      pendingTimer = 0;
      // Run the scan when the page is idle; the timeout guarantee means it still runs on busy
      // pages. A 70 ms time slice keeps the content script responsive to the agent's messages.
      if (window.requestIdleCallback) {
        try {
          pendingIdle = window.requestIdleCallback(function () {
            pendingIdle = 0;
            executeReport();
          }, { timeout: 700 });
          return;
        } catch (e) {}
      }
      executeReport();
    }, delay);
  }

  // Escape also leaves reader mode, like the on-screen button.
  document.addEventListener('keydown', function (e) {
    if (active && e.key === 'Escape') setReader(false);
  }, true);

  return {
    set: setReader,
    isActive: function () { return active; },
    available: isAvailable,
    report: reportAvailability,
  };
};
