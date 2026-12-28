(function () {
  var opts = window.__wkSnapOpts || {};
  window.__wkSnapOpts = undefined;
  var st = window.__wkSnap || (window.__wkSnap = { ids: new WeakMap(), refs: new Map(), n: 0, prev: null });
  var SEL = 'a[href],button,input,select,textarea,[contenteditable]:not([contenteditable="false"]),[role],[onclick]';
  var found = [];
  var seen = new Set();

  function clean(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }

  function visible(el) {
    if (el.getAttribute('aria-hidden') === 'true') return false;
    var win = el.ownerDocument.defaultView;
    if (!win) return false;
    var cs = win.getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
    if (parseFloat(cs.opacity) === 0) return false;
    if (el.getClientRects().length === 0) return false;
    var r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  }

  function skipRole(el) {
    var r = (el.getAttribute('role') || '').trim().toLowerCase();
    return r === 'presentation' || r === 'none';
  }

  function roleOf(el) {
    var r = (el.getAttribute('role') || '').trim().toLowerCase();
    if (r) return r.split(/\s+/)[0];
    var tag = el.tagName;
    if (tag === 'A') return 'link';
    if (tag === 'BUTTON') return 'button';
    if (tag === 'SELECT') return 'combobox';
    if (tag === 'TEXTAREA') return 'textbox';
    if (tag === 'INPUT') {
      var t = (el.type || 'text').toLowerCase();
      if (t === 'button' || t === 'submit' || t === 'reset' || t === 'image') return 'button';
      if (t === 'checkbox') return 'checkbox';
      if (t === 'radio') return 'radio';
      if (t === 'range') return 'slider';
      return 'textbox';
    }
    if (el.isContentEditable) return 'textbox';
    return 'generic';
  }

  function isSensitive(el) {
    if (el.tagName === 'INPUT' && (el.getAttribute('type') || '').toLowerCase() === 'password') return true;
    // a show button turns a password field into plain text, so its name and label count too
    var names = ['name', 'id', 'aria-label', 'placeholder'].map(function (a) { return el.getAttribute(a) || ''; });
    if (el.labels && el.labels.length) names.push(el.labels[0].textContent);
    if (el.tagName === 'INPUT' && /passw|passcode|pwd|\uBE44\uBC00\uBC88\uD638|\uC554\uD638/i.test(names.join(' '))) return true;
    var toks = (el.getAttribute('autocomplete') || '').trim().toLowerCase().split(/\s+/);
    for (var i = 0; i < toks.length; i++) {
      if (['one-time-code', 'current-password', 'new-password'].indexOf(toks[i]) !== -1 || toks[i].indexOf('cc-') === 0) return true;
    }
    return false;
  }

  function valueOf(el) {
    if (isSensitive(el)) return 'hidden';
    var tag = el.tagName;
    if (tag === 'INPUT') {
      var t = (el.getAttribute('type') || 'text').toLowerCase();
      if (t === 'checkbox' || t === 'radio') return el.checked ? 'checked' : 'unchecked';
      if (t === 'button' || t === 'submit' || t === 'reset' || t === 'image') return '';
      return String(el.value).slice(0, 200);
    }
    if (tag === 'TEXTAREA' || tag === 'SELECT') return String(el.value).slice(0, 200);
    if (el.isContentEditable) return clean(el.textContent).slice(0, 200);
    return '';
  }

  function labelOf(el) {
    var a = clean(el.getAttribute('aria-label'));
    if (a) return a.slice(0, 120);
    var lb = el.getAttribute('aria-labelledby');
    if (lb) {
      var parts = [];
      lb.split(/\s+/).forEach(function (id) {
        var n = el.ownerDocument.getElementById(id);
        if (n) parts.push(n.textContent);
      });
      var j = clean(parts.join(' '));
      if (j) return j.slice(0, 120);
    }
    if (el.labels && el.labels.length) {
      var lt = clean(el.labels[0].textContent);
      if (lt) return lt.slice(0, 120);
    }
    if (el.tagName === 'INPUT' && (el.type === 'button' || el.type === 'submit' || el.type === 'reset')) {
      return clean(el.value).slice(0, 120);
    }
    var txt = clean(el.textContent);
    if (txt) return txt.slice(0, 120);
    var ph = clean(el.getAttribute('placeholder') || el.getAttribute('alt') || el.getAttribute('title'));
    return ph.slice(0, 120);
  }

  function refOf(el) {
    var r = st.ids.get(el);
    if (!r) {
      st.n += 1;
      r = 'e' + st.n;
      st.ids.set(el, r);
    }
    st.refs.set(r, new WeakRef(el));
    return r;
  }

  function collect(root) {
    var nodes = root.querySelectorAll('*');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (el.matches(SEL) && !seen.has(el) && !skipRole(el)) {
        seen.add(el);
        if (visible(el)) found.push(el);
      }
      if (el.shadowRoot) collect(el.shadowRoot);
      if (el.tagName === 'IFRAME') {
        try {
          var d = el.contentDocument;
          if (d) collect(d);
        } catch (e) {}
      }
    }
  }

  collect(document);

  var lines = found.map(function (el) {
    return {
      ref: refOf(el),
      role: roleOf(el),
      label: labelOf(el),
      value: valueOf(el),
      disabled: !!(el.disabled || el.getAttribute('aria-disabled') === 'true')
    };
  });

  var cur = new Map();
  lines.forEach(function (l) { cur.set(l.ref, l); });

  var out = { url: location.href, title: document.title };
  if (opts.delta && st.prev) {
    var added = [];
    var changed = [];
    var removed = [];
    lines.forEach(function (l) {
      var p = st.prev.get(l.ref);
      if (!p) added.push(l);
      else if (p.role !== l.role || p.label !== l.label || p.value !== l.value || p.disabled !== l.disabled) changed.push(l);
    });
    st.prev.forEach(function (p, ref) { if (!cur.has(ref)) removed.push(p); });
    out.delta = true;
    out.added = added;
    out.changed = changed;
    out.removed = removed;
  } else {
    out.lines = lines;
  }
  st.prev = cur;
  return out;
})()
