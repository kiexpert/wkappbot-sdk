(function () {
  var opts = window.__wkFindOpts || {};
  window.__wkFindOpts = undefined;
  var D = window.__wkDom;
  if (!D) return { ok: false, error: 'dom helper missing' };
  var query = String(opts.query == null ? '' : opts.query);
  var limit = Math.min(Math.max(Number(opts.limit) || 20, 1), 100);
  var role = String(opts.role || '').trim().toLowerCase();
  var hit;
  if (opts.regex) {
    var re;
    try { re = new RegExp(query, 'i'); } catch (e) { return { ok: false, error: 'bad_regex', query: query }; }
    hit = function (s) { re.lastIndex = 0; return re.test(s); };
  } else {
    var needle = query.toLowerCase();
    hit = function (s) { return s.toLowerCase().indexOf(needle) !== -1; };
  }

  function lineOf(el) {
    return {
      ref: D.refOf(el),
      role: D.roleOf(el),
      label: D.labelOf(el),
      value: D.valueOf(el),
      disabled: !!(el.disabled || el.getAttribute('aria-disabled') === 'true')
    };
  }

  var found = D.collect(document);
  var matches = [];
  var total = 0;
  for (var i = 0; i < found.length; i++) {
    var l = lineOf(found[i]);
    if (role && l.role !== role) continue;
    if (!hit([l.role, l.label, l.value].join(' '))) continue;
    total += 1;
    if (matches.length < limit) matches.push(l);
  }
  return {
    ok: true,
    query: query,
    regex: !!opts.regex,
    url: location.href,
    title: document.title,
    total: total,
    truncated: total > matches.length,
    matches: matches
  };
})()
