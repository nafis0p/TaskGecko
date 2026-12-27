(function () {
  if (window.top !== window) return;
  if (document.getElementById('browser-agent-video-speed')) return;

  var speeds = [1, 1.25, 1.5, 2];
  var labels = ['1\u00d7', '1.25\u00d7', '1.5\u00d7', '2\u00d7'];
  var index = 0;

  var button = document.createElement('button');
  button.id = 'browser-agent-video-speed';
  button.type = 'button';
  button.title = 'Video speed';
  button.setAttribute('aria-label', 'Change video playback speed');
  button.textContent = labels[index];
  button.style.cssText = [
    'position:fixed', 'right:14px', 'bottom:156px', 'z-index:2147483646',
    'min-width:48px', 'height:36px', 'padding:0 10px', 'border:0', 'border-radius:18px',
    'background:#2b2a33', 'color:#ffffff', 'font:600 13px/36px sans-serif',
    'text-align:center', 'box-shadow:0 3px 12px rgba(0,0,0,.35)',
    'display:none', 'cursor:pointer', 'touch-action:manipulation', 'opacity:.92',
  ].join(';');

  function shadowRootOf(el) {
    if (!el) return null;
    try { return el.openOrClosedShadowRoot || el.shadowRoot || null; } catch (e) { return null; }
  }

  var deepCacheAt = 0;
  var deepCache = [];
  var observedRoots = [];

  // Mutations inside a shadow tree are invisible to a document observer, so discovered roots are
  // observed too; otherwise a custom player could add its video without the button ever appearing.
  function observeShadowRoot(root) {
    if (!window.MutationObserver || !root) return;
    for (var i = 0; i < observedRoots.length; i++) {
      if (observedRoots[i] === root) return;
    }
    if (observedRoots.length >= 40) return;
    observedRoots.push(root);
    try {
      new MutationObserver(function () { queueUpdate(true); }).observe(root, {
        childList: true, subtree: true,
      });
    } catch (e) {}
  }

  // Videos may live inside open or closed shadow trees (custom players). The shadow walk is
  // bounded and cached briefly, so mutation-heavy pages do not pay for it on every update.
  function deepVideos(force) {
    var now = Date.now();
    if (!force && now - deepCacheAt < 1000) return deepCache;
    deepCacheAt = now;
    var out = [];
    var start = now;
    function collect(root, depth) {
      if (!root || depth > 6 || out.length >= 80 || Date.now() - start > 50) return;
      try {
        var list = root.querySelectorAll ? root.querySelectorAll('video') : [];
        for (var i = 0; i < list.length && out.length < 80; i++) {
          if (out.indexOf(list[i]) < 0) out.push(list[i]);
        }
        var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (var j = 0; j < all.length && out.length < 80; j++) {
          if ((j & 63) === 0 && Date.now() - start > 50) return;
          var sr = shadowRootOf(all[j]);
          if (sr) {
            observeShadowRoot(sr);
            collect(sr, depth + 1);
          }
        }
      } catch (e) {}
    }
    collect(document, 0);
    deepCache = out;
    return out;
  }

  function videos(force) {
    var out = [];
    var light = document.querySelectorAll('video');
    for (var i = 0; i < light.length; i++) out.push(light[i]);
    var deep = deepVideos(force);
    for (var j = 0; j < deep.length; j++) {
      if (out.indexOf(deep[j]) < 0) out.push(deep[j]);
    }
    return out;
  }
  function hasVideo(force) {
    return videos(force).length > 0;
  }
  function apply(force) {
    var list = videos(force);
    for (var i = 0; i < list.length; i++) {
      try { list[i].playbackRate = speeds[index]; } catch (e) {}
    }
  }
  function mount(force) {
    var parent = document.body || document.documentElement;
    if (!parent) return;
    if (!button.isConnected) parent.appendChild(button);
    var show = hasVideo(force);
    button.style.display = show ? 'block' : 'none';
    button.textContent = labels[index];
  }
  function update(force) {
    mount(force);
  }

  button.addEventListener('click', function (event) {
    event.preventDefault();
    event.stopPropagation();
    index = (index + 1) % speeds.length;
    apply(true);
    mount(false);
  }, true);

  // Keep a chosen speed when a site starts another video in the same page. This runs even if the
  // video was hidden or added before the next regular update.
  document.addEventListener('play', function (event) {
    var el = event.target;
    if (el && String(el.tagName).toLowerCase() === 'video') {
      try { el.playbackRate = speeds[index]; } catch (e) {}
      mount(true);
    }
  }, true);

  var scheduled = false;
  var pendingForce = false;
  function queueUpdate(force) {
    if (force) pendingForce = true;
    if (scheduled) return;
    scheduled = true;
    setTimeout(function () {
      scheduled = false;
      var f = pendingForce;
      pendingForce = false;
      update(f);
    }, 150);
  }

  if (window.MutationObserver) {
    new MutationObserver(function () { queueUpdate(false); }).observe(document.documentElement, {
      childList: true, subtree: true,
    });
  }
  window.addEventListener('loadedmetadata', function () { update(true); }, true);
  window.addEventListener('resize', function () { update(false); }, { passive: true });
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { update(true); }, { once: true });
  }
  update(true);
})();
