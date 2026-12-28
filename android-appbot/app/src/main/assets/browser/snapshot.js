(function () {
  var opts = window.__wkSnapOpts || {};
  window.__wkSnapOpts = undefined;
  var D = window.__wkDom;
  if (!D) return { error: 'dom helper missing' };
  var st = D.state;
  var found = D.collect(document);

  var lines = found.map(function (el) {
    return {
      ref: D.refOf(el),
      role: D.roleOf(el),
      label: D.labelOf(el),
      value: D.valueOf(el),
      disabled: !!(el.disabled || el.getAttribute('aria-disabled') === 'true')
    };
  });

  var cur = new Map();
  lines.forEach(function (l) { cur.set(l.ref, l); });

  var url = location.href;
  var out = { url: url, title: document.title };
  if (opts.delta) {
    if (st.prev) {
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
      if (st.prevUrl && st.prevUrl !== url) out.urlChanged = true;
    } else {
      // A new document (for example after a navigation) has no previous list: answer every line and say so.
      out.delta = true;
      out.reset = true;
      out.lines = lines;
    }
  } else {
    out.lines = lines;
  }
  st.prev = cur;
  st.prevUrl = url;
  return out;
})()
