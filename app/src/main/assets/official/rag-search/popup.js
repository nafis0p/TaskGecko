(function () {
  var version = document.getElementById('version');
  if (!version) return;
  try {
    var manifest = browser.runtime.getManifest();
    if (manifest && manifest.version) {
      version.textContent = 'Version ' + manifest.version + ' \u00b7 Three search modes';
    }
  } catch (e) {}
})();
