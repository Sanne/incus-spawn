// Client-side documentation search. Loads the build-time search index on demand
// when the user clicks Search or presses / or Cmd/Ctrl+K, so initial page load
// stays free of search data.
(function() {
  var script = document.currentScript;
  var indexUrl = (script && script.dataset.searchIndex) || '/search-index.json';
  var entries = null;
  var loading = null;
  var dialog = null;
  var input = null;
  var list = null;
  var status = null;
  var active = -1;
  var current = [];

  function loadIndex() {
    if (entries) return Promise.resolve(entries);
    if (!loading) {
      loading = fetch(indexUrl).then(function(r) {
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.json();
      }).then(function(data) {
        entries = data.map(function(e) {
          return {
            u: e.u, p: e.p, t: e.t, b: e.b, g: e.g,
            pl: e.p.toLowerCase(), tl: e.t.toLowerCase(), bl: e.b.toLowerCase()
          };
        });
        return entries;
      });
    }
    return loading;
  }

  function appendHighlighted(parent, text, terms) {
    if (!text) return;
    if (!terms.length) { parent.appendChild(document.createTextNode(text)); return; }
    var lower = text.toLowerCase();
    var pos = 0;
    while (pos < text.length) {
      var bestIdx = -1;
      var bestLen = 0;
      for (var i = 0; i < terms.length; i++) {
        var idx = lower.indexOf(terms[i], pos);
        if (idx >= 0 && (bestIdx < 0 || idx < bestIdx || (idx === bestIdx && terms[i].length > bestLen))) {
          bestIdx = idx;
          bestLen = terms[i].length;
        }
      }
      if (bestIdx < 0) {
        parent.appendChild(document.createTextNode(text.slice(pos)));
        break;
      }
      if (bestIdx > pos) parent.appendChild(document.createTextNode(text.slice(pos, bestIdx)));
      var mark = document.createElement('mark');
      mark.textContent = text.slice(bestIdx, bestIdx + bestLen);
      parent.appendChild(mark);
      pos = bestIdx + bestLen;
    }
  }

  function excerpt(body, lower, terms) {
    if (!body) return '';
    var first = -1;
    for (var i = 0; i < terms.length; i++) {
      var idx = lower.indexOf(terms[i]);
      if (idx >= 0 && (first < 0 || idx < first)) first = idx;
    }
    var start = first > 50 ? Math.max(0, body.lastIndexOf(' ', first - 35)) : 0;
    var end = Math.min(body.length, start + 150);
    if (end < body.length) {
      var sp = body.lastIndexOf(' ', end);
      if (sp > start + 80) end = sp;
    }
    return (start > 0 ? '\u2026' : '') + body.slice(start, end).trim() + (end < body.length ? '\u2026' : '');
  }

  function score(e, phrase, terms) {
    var s = 0;
    for (var i = 0; i < terms.length; i++) {
      var term = terms[i];
      var inT = e.tl.indexOf(term);
      var inP = e.pl.indexOf(term);
      var inB = e.bl.indexOf(term);
      if (inT < 0 && inP < 0 && inB < 0) return 0;
      if (inT === 0) s += 60;
      else if (inT > 0) s += 38;
      if (inP === 0) s += 40;
      else if (inP > 0) s += 24;
      if (inB >= 0) s += 8;
    }
    if (e.tl === phrase) s += 140;
    else if (e.tl.indexOf(phrase) === 0) s += 90;
    else if (e.tl.indexOf(phrase) > 0) s += 55;
    if (e.pl.indexOf(phrase) >= 0) s += 45;
    if (e.bl.indexOf(phrase) >= 0) s += 16;
    if (e.u.indexOf('#') < 0) s += 12;
    return s;
  }

  function setActive(index) {
    var items = list.querySelectorAll('.search-result');
    if (!items.length) { active = -1; return; }
    active = (index + items.length) % items.length;
    items.forEach(function(el, i) {
      el.classList.toggle('active', i === active);
      el.setAttribute('aria-selected', i === active ? 'true' : 'false');
    });
    items[active].scrollIntoView({ block: 'nearest' });
  }

  function render(query) {
    list.textContent = '';
    active = -1;
    current = [];
    var phrase = query.trim().toLowerCase();
    if (!phrase) {
      status.textContent = 'Type to search docs and guides.';
      return;
    }
    if (!entries) {
      status.textContent = 'Loading search index\u2026';
      return;
    }
    var terms = phrase.split(/\s+/).filter(Boolean);
    var scored = [];
    for (var i = 0; i < entries.length; i++) {
      var s = score(entries[i], phrase, terms);
      if (s > 0) scored.push({ e: entries[i], s: s });
    }
    scored.sort(function(a, b) { return b.s - a.s; });
    current = scored.slice(0, 12).map(function(x) { return x.e; });

    if (!current.length) {
      status.textContent = 'No matching docs or guides.';
      return;
    }
    status.textContent = scored.length + (scored.length === 1 ? ' match' : ' matches');

    current.forEach(function(item, idx) {
      var a = document.createElement('a');
      a.className = 'search-result';
      a.href = item.u;
      a.setAttribute('role', 'option');
      a.setAttribute('aria-selected', 'false');

      var head = document.createElement('div');
      head.className = 'search-result-head';
      var title = document.createElement('span');
      title.className = 'search-result-title';
      appendHighlighted(title, item.t, terms);
      head.appendChild(title);

      var badge = document.createElement('span');
      badge.className = 'search-badge' + (item.g ? ' search-badge-guide' : '');
      badge.textContent = item.g ? 'Guide' : 'Doc';
      head.appendChild(badge);
      a.appendChild(head);

      if (item.t !== item.p) {
        var crumb = document.createElement('div');
        crumb.className = 'search-result-page';
        appendHighlighted(crumb, item.p, terms);
        a.appendChild(crumb);
      }

      var snip = excerpt(item.b, item.bl, terms);
      if (snip) {
        var body = document.createElement('div');
        body.className = 'search-result-snippet';
        appendHighlighted(body, snip, terms);
        a.appendChild(body);
      }

      a.addEventListener('mouseenter', function() { setActive(idx); });
      a.addEventListener('click', function() { dialog.close(); });
      list.appendChild(a);
    });
    setActive(0);
  }

  function ensureDialog() {
    if (dialog) return;
    dialog = document.createElement('dialog');
    dialog.className = 'search-dialog';
    dialog.setAttribute('aria-label', 'Search documentation');
    dialog.innerHTML =
      '<div class="search-box">' +
        '<div class="search-input-row">' +
          '<svg class="search-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">' +
            '<path fill="currentColor" d="M10.68 11.74a6 6 0 0 1-7.922-8.982 6 6 0 0 1 8.982 7.922l3.04 3.04a.749.749 0 0 1-.326 1.275.749.749 0 0 1-.734-.215ZM11.5 7a4.499 4.499 0 1 0-8.997 0A4.499 4.499 0 0 0 11.5 7Z"/>' +
          '</svg>' +
          '<input type="search" class="search-input" placeholder="Search docs and guides\u2026" autocomplete="off" spellcheck="false" aria-label="Search docs and guides">' +
          '<button type="button" class="search-close" aria-label="Close search"><kbd>Esc</kbd></button>' +
        '</div>' +
        '<div class="search-status" aria-live="polite"></div>' +
        '<div class="search-results" role="listbox" aria-label="Search results"></div>' +
        '<div class="search-foot"><span><kbd>\u2191</kbd><kbd>\u2193</kbd> navigate</span><span><kbd>\u21b5</kbd> open</span><span><kbd>Esc</kbd> close</span></div>' +
      '</div>';
    document.body.appendChild(dialog);

    input = dialog.querySelector('.search-input');
    list = dialog.querySelector('.search-results');
    status = dialog.querySelector('.search-status');

    dialog.querySelector('.search-close').addEventListener('click', function() { dialog.close(); });
    dialog.addEventListener('click', function(e) { if (e.target === dialog) dialog.close(); });
    input.addEventListener('input', function() { render(input.value); });
    input.addEventListener('keydown', function(e) {
      if (e.key === 'ArrowDown') { e.preventDefault(); setActive(active + 1); }
      else if (e.key === 'ArrowUp') { e.preventDefault(); setActive(active - 1); }
      else if (e.key === 'Enter' && active >= 0 && current[active]) {
        e.preventDefault();
        var href = current[active].u;
        dialog.close();
        location.href = href;
      }
    });
  }

  function openSearch() {
    ensureDialog();
    if (!dialog.open) dialog.showModal();
    input.focus();
    input.select();
    render(input.value);
    loadIndex().then(function() { render(input.value); }).catch(function() {
      status.textContent = 'Could not load the search index.';
    });
  }

  document.querySelectorAll('[data-search-open]').forEach(function(btn) {
    btn.addEventListener('click', openSearch);
  });

  document.addEventListener('keydown', function(e) {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
      e.preventDefault();
      if (dialog && dialog.open) dialog.close();
      else openSearch();
      return;
    }
    if (e.key === '/' && !e.metaKey && !e.ctrlKey && !e.altKey) {
      var tag = document.activeElement && document.activeElement.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || (document.activeElement && document.activeElement.isContentEditable)) return;
      if (dialog && dialog.open) return;
      e.preventDefault();
      openSearch();
    }
  });
})();
