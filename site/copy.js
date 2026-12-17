// The Copy button on a code box: each command of the homepage's install box, and each docs block
// whose fence names a language, which render.js wraps in a .copy-box. One component, so both look
// and behave the same.
(function() {
  var panels = document.querySelectorAll('.install-tabs .tab-panel, .copy-box');
  if (!panels.length) return;
  var live = document.createElement('span');
  live.className = 'sr-only';
  live.setAttribute('aria-live', 'polite');
  document.body.appendChild(live);

  panels.forEach(function(panel) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'copy-btn';
    btn.textContent = 'Copy';
    btn.setAttribute('aria-label', panel.classList.contains('copy-box') ? 'Copy code' : 'Copy install command');
    btn.addEventListener('click', function() {
      var code = panel.querySelector('code');
      if (!code) return;
      navigator.clipboard.writeText(code.textContent.replace(/\n$/, '')).then(function() {
        btn.textContent = 'Copied!';
        btn.classList.add('copied');
        live.textContent = 'Copied to clipboard';
        setTimeout(function() {
          btn.textContent = 'Copy';
          btn.classList.remove('copied');
          live.textContent = '';
        }, 1500);
      });
    });
    panel.appendChild(btn);
  });
})();
