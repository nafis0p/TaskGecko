(function () {
  var list = document.getElementById('list');
  var subtitle = document.getElementById('subtitle');
  var status = document.getElementById('status');
  var rescan = document.getElementById('rescan');
  var copyAll = document.getElementById('copy-all');
  var tabId = null;
  var current = [];
  var statusTimer = 0;

  function showStatus(text, isError) {
    if (!text) {
      status.hidden = true;
      return;
    }
    status.hidden = false;
    status.textContent = text;
    status.className = 'status' + (isError ? ' err' : '');
    clearTimeout(statusTimer);
    statusTimer = setTimeout(function () { status.hidden = true; }, 4500);
  }

  function formatBytes(n) {
    n = Number(n) || 0;
    if (!n) return '';
    if (n >= 1024 * 1024 * 1024) return (n / (1024 * 1024 * 1024)).toFixed(1) + ' GB';
    if (n >= 1024 * 1024) return (n / (1024 * 1024)).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }

  function formatTime(sec) {
    sec = Number(sec) || 0;
    if (!sec) return '';
    var s = Math.round(sec);
    var m = Math.floor(s / 60);
    var r = s % 60;
    if (m >= 60) {
      var h = Math.floor(m / 60);
      m = m % 60;
      return h + ':' + (m < 10 ? '0' : '') + m + ':' + (r < 10 ? '0' : '') + r;
    }
    return m + ':' + (r < 10 ? '0' : '') + r;
  }

  function fileNameFromUrl(url) {
    try {
      var u = new URL(url);
      var part = decodeURIComponent((u.pathname.split('/').pop() || '').split('?')[0]);
      if (part && part.length < 100) return part;
      return u.hostname + (u.pathname === '/' ? '' : u.pathname);
    } catch (e) {
      return url;
    }
  }

  function titleFor(item) {
    if (item.title) return item.title;
    if (/^(blob:|data:)/i.test(item.url)) return item.kind === 'audio' ? 'Audio stream' : 'Video stream';
    return fileNameFromUrl(item.url);
  }

  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(text).then(function () { return true; }, function () { return fallbackCopy(text); });
    }
    return Promise.resolve(fallbackCopy(text));
  }

  function fallbackCopy(text) {
    var ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    var ok = false;
    try { ok = document.execCommand('copy'); } catch (e) {}
    document.body.removeChild(ta);
    return ok;
  }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }

  function render(items) {
    list.textContent = '';
    if (!items || !items.length) {
      var empty = el('div', 'empty');
      empty.appendChild(el('strong', null, 'No media found yet'));
      empty.appendChild(document.createTextNode('Play a video or audio file, or open a page with a stream, then tap Scan again.'));
      list.appendChild(empty);
      return;
    }
    items.forEach(function (item) {
      var card = el('div', 'card');
      var head = el('div', 'card-head');
      var kind = item.kind || 'video';
      head.appendChild(el('span', 'kind ' + kind, kind === 'stream' ? 'stream' : kind));
      head.appendChild(el('div', 'card-title', titleFor(item)));
      card.appendChild(head);

      var meta = [];
      if (item.source === 'network') meta.push('Network');
      else if (item.source === 'link') meta.push('Page link');
      else meta.push('Page media');
      if (item.mime) meta.push(item.mime);
      if (item.size) meta.push(formatBytes(item.size));
      if (item.duration) meta.push(formatTime(item.duration));
      card.appendChild(el('div', 'card-meta', meta.join('  \u00b7  ')));
      card.appendChild(el('div', 'card-url', item.url));

      var actions = el('div', 'card-actions');
      var dl = el('button', 'btn primary', 'Download');
      var isPlaylist = /\.(m3u8|mpd)(?:$|[?#])/i.test(item.url);
      var canDownload = /^https?:/i.test(item.url) && !isPlaylist;
      if (!canDownload) {
        dl.disabled = true;
        if (isPlaylist) dl.title = 'Playlist link \u2013 copy it for a stream player';
        else dl.title = 'This in-page stream cannot be downloaded directly';
      }
      dl.addEventListener('click', function () {
        dl.disabled = true;
        dl.textContent = 'Starting...';
        var headers = {};
        if (/fbcdn\.net|facebook\.com/i.test(item.url)) headers.Referer = 'https://www.facebook.com/';
        else if (/twimg\.com|twitter\.com|x\.com/i.test(item.url)) headers.Referer = 'https://twitter.com/';
        else if (/youtube\.com|googlevideo\.com|ytimg\.com/i.test(item.url)) headers.Referer = 'https://www.youtube.com/';
        browser.runtime.sendMessage({
          op: 'download_media',
          url: item.url,
          filename: titleFor(item),
          pageTitle: subtitle.textContent,
          headers: headers
        }).then(function (r) {
          if (r && r.ok) {
            showStatus('Download started: ' + titleFor(item));
            dl.textContent = 'Started';
          } else {
            showStatus('Could not download: ' + ((r && r.error) || 'unknown error'), true);
            dl.disabled = false;
            dl.textContent = 'Download';
          }
        }, function (e) {
          showStatus('Could not download: ' + String(e && e.message || e), true);
          dl.disabled = false;
          dl.textContent = 'Download';
        });
      });
      actions.appendChild(dl);

      var copy = el('button', 'btn', 'Copy link');
      copy.addEventListener('click', function () {
        copyText(item.url).then(function (ok) {
          showStatus(ok ? 'Link copied' : 'Could not copy the link', !ok);
        });
      });
      actions.appendChild(copy);

      if (/^https?:/i.test(item.url)) {
        var open = el('button', 'btn', 'Open');
        open.addEventListener('click', function () {
          browser.tabs.create({ url: item.url });
        });
        actions.appendChild(open);
      }
      card.appendChild(actions);
      list.appendChild(card);
    });
  }

  function load() {
    showStatus('', false);
    subtitle.textContent = 'Finding media on this page...';
    browser.tabs.query({ active: true, currentWindow: true }).then(function (tabs) {
      var tab = tabs && tabs[0];
      if (!tab) {
        subtitle.textContent = 'No active tab';
        render([]);
        return;
      }
      tabId = tab.id;
      subtitle.textContent = tab.title || tab.url || 'Current page';
      return browser.runtime.sendMessage({ op: 'media_list', tabId: tabId }).then(function (r) {
        current = (r && r.items) || [];
        render(current);
        if (!current.length) subtitle.textContent = (tab.title || tab.url || 'Current page');
      }, function (e) {
        showStatus('Could not scan this page: ' + String(e && e.message || e), true);
        render([]);
      });
    }, function (e) {
      subtitle.textContent = 'Could not read the active tab';
      showStatus(String(e && e.message || e), true);
      render([]);
    });
  }

  rescan.addEventListener('click', load);
  copyAll.addEventListener('click', function () {
    if (!current.length) {
      showStatus('There are no links to copy', true);
      return;
    }
    var text = current.map(function (x) { return x.url; }).join('\n');
    copyText(text).then(function (ok) {
      showStatus(ok ? 'Copied ' + current.length + ' link' + (current.length === 1 ? '' : 's') : 'Could not copy the links', !ok);
    });
  });
  load();
})();
