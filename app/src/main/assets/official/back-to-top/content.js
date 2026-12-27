(function () {
  if (window.top !== window) return;
  if (document.getElementById('browser-agent-back-to-top')) return;

  var button = document.createElement('button');
  button.id = 'browser-agent-back-to-top';
  button.type = 'button';
  button.title = 'Back to top';
  button.setAttribute('aria-label', 'Back to top');
  button.textContent = '\u2191';
  button.style.cssText = [
    'position:fixed', 'right:14px', 'bottom:104px', 'z-index:2147483646',
    'width:44px', 'height:44px', 'padding:0', 'border:0', 'border-radius:50%',
    'background:#2b2a33', 'color:#ffffff', 'font:600 24px/44px sans-serif',
    'text-align:center', 'box-shadow:0 3px 12px rgba(0,0,0,.35)',
    'display:none', 'cursor:pointer', 'touch-action:manipulation', 'opacity:.92',
  ].join(';');

  function mount() {
    var parent = document.body || document.documentElement;
    if (parent && !button.isConnected) parent.appendChild(button);
  }

  // Some sites (and web apps) scroll an inner container instead of the window, so the element
  // that was last scrolled is remembered and used both to show the button and to scroll back.
  var activeScroller = null;

  function windowY() {
    return window.scrollY || window.pageYOffset ||
      (document.documentElement && document.documentElement.scrollTop) ||
      (document.body && document.body.scrollTop) || 0;
  }

  function currentY() {
    var y = windowY();
    if (activeScroller && activeScroller.isConnected) {
      y = Math.max(y, activeScroller.scrollTop || 0);
    }
    return y;
  }

  var shown = false;
  function update() {
    mount();
    var show = currentY() > 480;
    if (show !== shown) {
      shown = show;
      button.style.display = show ? 'block' : 'none';
    }
  }

  function scrollToTop(el) {
    try {
      el.scrollTo({ top: 0, left: 0, behavior: 'smooth' });
    } catch (e) {
      try { el.scrollTo(0, 0); } catch (x) {}
    }
  }

  button.addEventListener('click', function (event) {
    event.preventDefault();
    event.stopPropagation();
    if (activeScroller && activeScroller.isConnected && activeScroller.scrollTop > 0) {
      scrollToTop(activeScroller);
    }
    scrollToTop(window);
    update();
  }, true);

  function onScroll(event) {
    var target = event.target;
    if (target && target.nodeType === 1 && target !== document.documentElement && target !== document.body) {
      if ((target.scrollTop || 0) > 0) activeScroller = target;
    } else if (windowY() <= 0) {
      activeScroller = null;
    }
    update();
  }

  window.addEventListener('scroll', onScroll, { capture: true, passive: true });
  window.addEventListener('resize', update, { passive: true });

  // Pages that replace their content (or remove their body) need the button put back.
  var scheduled = false;
  function queueUpdate() {
    if (scheduled) return;
    scheduled = true;
    setTimeout(function () {
      scheduled = false;
      update();
    }, 150);
  }
  if (window.MutationObserver) {
    new MutationObserver(queueUpdate).observe(document.documentElement, {
      childList: true, subtree: true,
    });
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', update, { once: true });
  }
  update();
})();
