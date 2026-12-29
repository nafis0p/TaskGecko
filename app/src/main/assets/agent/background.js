// Loads files for the page scripts with the add-on's own rights, so it may reach other sites.
// Used for the offline copy of a page (images, style sheets, fonts) and for reading the captions of
// videos (web pages and caption files of other sites, and POST requests to the YouTube app interface).
//
// Message: { op: 'fetch', url, as: 'text' | 'data', max, method, headers, body, credentials }
// credentials is include (cookies are sent, the default) or omit.

// Subtitle files are often requested only when the player opens captions (Twitter/X, Facebook),
// and their URLs are hidden inside player JSON. Remember caption requests per tab so the content
// script can try them when Ask AI reads the video's captions.
var captionUrls = {};

function isCaptionUrl(url) {
  var u = String(url || '');
  return /\.(?:vtt|srt)(?:$|[?#])/i.test(u) || /\/subtitles?\//i.test(u) ||
    /caption|subtitle/i.test(u) && /\.(?:vtt|srt|json|m3u8)(?:$|[?#])/i.test(u);
}

if (browser.webRequest && browser.webRequest.onBeforeRequest) {
  browser.webRequest.onBeforeRequest.addListener(
    function (d) {
      if (!d || d.tabId == null || d.tabId < 0 || !isCaptionUrl(d.url)) return;
      var list = captionUrls[d.tabId] || (captionUrls[d.tabId] = []);
      if (list.indexOf(d.url) < 0) {
        list.push(d.url);
        if (list.length > 30) list.shift();
      }
    },
    { urls: ['<all_urls>'] },
  );
}

if (browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener(function (tabId) { delete captionUrls[tabId]; });
}
if (browser.tabs && browser.tabs.onUpdated) {
  browser.tabs.onUpdated.addListener(function (tabId, change) {
    if (change && change.url) delete captionUrls[tabId];
  });
}

browser.runtime.onMessage.addListener(function (msg, sender) {
  if (!msg || msg.op !== 'fetch') {
    if (msg && msg.op === 'get_captions') {
      var tabId = msg.tabId != null ? msg.tabId : (sender && sender.tab ? sender.tab.id : -1);
      return Promise.resolve({ ok: true, urls: (captionUrls[tabId] || []).slice() });
    }
    return undefined;
  }
  return load(msg);
});

function toDataUrl(blob) {
  return new Promise(function (resolve, reject) {
    var reader = new FileReader();
    reader.onload = function () { resolve(reader.result); };
    reader.onerror = function () { reject(reader.error); };
    reader.readAsDataURL(blob);
  });
}

// Reads a response while enforcing max even when the server sends no Content-Length or lies
// about it. Without this, a huge response would be downloaded and buffered before being rejected.
async function readLimited(resp, max, as) {
  if (!max || !resp.body || !resp.body.getReader) {
    var blob = await resp.blob();
    if (max && blob.size > max) return { tooBig: true };
    if (as === 'text') return { ok: true, text: await blob.text(), size: blob.size };
    return { ok: true, data: await toDataUrl(blob), size: blob.size };
  }
  var reader = resp.body.getReader();
  var chunks = [];
  var total = 0;
  try {
    while (true) {
      var part = await reader.read();
      if (part.done) break;
      var chunk = part.value;
      total += chunk.byteLength;
      if (total > max) {
        try { await reader.cancel(); } catch (e) {}
        return { tooBig: true };
      }
      chunks.push(chunk);
    }
  } catch (e) {
    try { await reader.cancel(); } catch (x) {}
    throw e;
  }
  var bodyBlob = new Blob(chunks, { type: resp.headers.get('content-type') || '' });
  if (as === 'text') return { ok: true, text: await bodyBlob.text(), size: bodyBlob.size };
  return { ok: true, data: await toDataUrl(bodyBlob), size: bodyBlob.size };
}

async function load(msg) {
  var timer;
  try {
    var ctrl = new AbortController();
    timer = setTimeout(function () { ctrl.abort(); }, 25000);
    var init = { credentials: msg.credentials || 'include', signal: ctrl.signal, redirect: 'follow' };
    if (msg.method) init.method = msg.method;
    if (msg.headers) init.headers = msg.headers;
    if (msg.body != null) init.body = msg.body;
    var resp = await fetch(msg.url, init);
    if (!resp.ok) return { ok: false, error: 'HTTP ' + resp.status };
    var max = msg.max;
    var len = parseInt(resp.headers.get('content-length') || '0', 10);
    if (max && len > max) return { ok: false, error: 'too big' };
    var result = await readLimited(resp, max, msg.as);
    if (result && result.tooBig) return { ok: false, error: 'too big' };
    return result;
  } catch (e) {
    return { ok: false, error: String(e && e.message ? e.message : e) };
  } finally {
    clearTimeout(timer);
  }
}
