(function () {
  var opts = window.__wkFillOpts || {};
  window.__wkFillOpts = undefined;
  var D = window.__wkDom;
  if (!D) return { ok: false, error: 'dom helper missing' };
  var st = D.state;
  var fields = opts.fields || [];
  var done = [];

  function failAt(error, index, ref, extra) {
    var r = { ok: false, error: error, field: index, ref: String(ref == null ? '' : ref), done: done };
    if (extra) Object.keys(extra).forEach(function (k) { r[k] = extra[k]; });
    return r;
  }

  function optText(sel) {
    var out = [];
    var os = sel.options || [];
    for (var i = 0; i < os.length && i < 20; i++) out.push(D.clean(os[i].textContent));
    return out;
  }

  function setText(el, text, clear) {
    var win = el.ownerDocument.defaultView;
    if (el.focus) el.focus();
    if (el.isContentEditable) {
      var prev = clear === false ? el.textContent : '';
      el.textContent = prev + text;
      el.dispatchEvent(new win.InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
      el.dispatchEvent(new win.Event('change', { bubbles: true }));
      return;
    }
    var cur = clear === false ? String(el.value == null ? '' : el.value) : '';
    var proto = el.tagName === 'TEXTAREA' ? win.HTMLTextAreaElement.prototype : win.HTMLInputElement.prototype;
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, cur + text);
    el.dispatchEvent(new win.Event('input', { bubbles: true }));
    el.dispatchEvent(new win.Event('change', { bubbles: true }));
  }

  for (var i = 0; i < fields.length; i++) {
    var f = fields[i] || {};
    var ref = String(f.ref == null ? '' : f.ref);
    var entry = st.refs.get(ref);
    var el = entry ? entry.deref() : undefined;
    if (!el || !el.isConnected) return failAt('stale_ref', i, ref);
    var win = el.ownerDocument.defaultView;
    var tag = el.tagName;
    var type = tag === 'INPUT' ? (el.type || 'text').toLowerCase() : '';

    if (tag === 'SELECT') {
      if (el.multiple) return failAt('multiple_select', i, ref);
      if (typeof f.value !== 'string') return failAt('select_needs_value', i, ref);
      var want = f.value;
      var optsList = el.options || [];
      var chosen = -1;
      for (var a = 0; a < optsList.length; a++) { if (optsList[a].value === want) { chosen = a; break; } }
      if (chosen < 0) for (var b = 0; b < optsList.length; b++) { if (D.clean(optsList[b].textContent) === D.clean(want)) { chosen = b; break; } }
      if (chosen < 0) for (var c = 0; c < optsList.length; c++) { if (D.clean(optsList[c].textContent).toLowerCase() === D.clean(want).toLowerCase()) { chosen = c; break; } }
      if (chosen < 0) return failAt('no_option', i, ref, { options: optText(el) });
      el.selectedIndex = chosen;
      el.dispatchEvent(new win.Event('input', { bubbles: true }));
      el.dispatchEvent(new win.Event('change', { bubbles: true }));
      done.push({ ref: ref, kind: 'select', value: String(el.value), label: D.clean(optsList[chosen].textContent).slice(0, 120) });
      continue;
    }

    if (tag === 'INPUT' && (type === 'checkbox' || type === 'radio')) {
      if (typeof f.checked !== 'boolean') return failAt('needs_checked', i, ref);
      if (type === 'radio') {
        if (!f.checked) return failAt('radio_cannot_clear', i, ref);
        if (!el.checked) el.click();
        if (!el.checked) return failAt('not_checked', i, ref);
        done.push({ ref: ref, kind: 'radio', checked: true });
      } else {
        if (el.checked !== f.checked) el.click();
        done.push({ ref: ref, kind: 'checkbox', checked: !!el.checked });
      }
      continue;
    }

    if (el.isContentEditable || tag === 'INPUT' || tag === 'TEXTAREA') {
      if (tag === 'INPUT' && ['button', 'submit', 'reset', 'image', 'range', 'color', 'file'].indexOf(type) !== -1) {
        return failAt('not_typable', i, ref);
      }
      if (typeof f.value !== 'string') return failAt('text_needs_value', i, ref);
      setText(el, f.value, f.clear);
      var readback = D.isSensitive(el) ? 'hidden' : (el.isContentEditable ? D.clean(el.textContent) : String(el.value)).slice(0, 200);
      done.push({ ref: ref, kind: 'textbox', value: readback });
      continue;
    }

    return failAt('not_fillable', i, ref);
  }

  return { ok: true, filled: done };
})()
