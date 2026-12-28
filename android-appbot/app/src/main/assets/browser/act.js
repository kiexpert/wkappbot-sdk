(function () {
  var o = window.__wkOp || {};
  window.__wkOp = undefined;

  function clean(s) { return String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); }

  function fail(error, extra) {
    var r = { ok: false, error: error };
    if (extra) Object.keys(extra).forEach(function (k) { r[k] = extra[k]; });
    return r;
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

  function covers(el, top) { return top === el || el.contains(top); }

  function expect(q) {
    var kind = String(q.kind || '');
    if (['text', 'text_gone', 'url'].indexOf(kind) === -1) return fail('bad_kind', { kind: kind });
    var value = String(q.value == null ? '' : q.value);
    var limit = Math.min(Math.max(Number(q.timeoutMs) || 5000, 0), 10000);
    var t0 = Date.now();
    function holds() {
      if (kind === 'url') return location.href.indexOf(value) !== -1;
      var body = document.body ? document.body.innerText : '';
      if (kind === 'text') return body.indexOf(value) !== -1;
      return body.indexOf(value) === -1;
    }
    return new Promise(function (resolve) {
      function tick() {
        var waited = Date.now() - t0;
        if (holds()) return resolve({ ok: true, result: 'seen', waitedMs: waited, limitMs: limit });
        if (waited >= limit) return resolve({ ok: true, result: 'not_seen', waitedMs: waited, limitMs: limit });
        setTimeout(tick, 100);
      }
      tick();
    });
  }

  if (o.op === 'expect') return expect(o);

  var st = window.__wkSnap;
  var entry = st && st.refs ? st.refs.get(String(o.ref)) : undefined;
  var el = entry ? entry.deref() : undefined;
  if (!el || !el.isConnected) return fail('stale_ref', { ref: String(o.ref || '') });

  var doc = el.ownerDocument;
  var win = doc.defaultView;
  var ref = String(o.ref);
  var action = o.action;

  if (action === 'click') {
    el.scrollIntoView({ block: 'center', inline: 'center' });
    var r = el.getBoundingClientRect();
    var x = r.left + r.width / 2;
    var y = r.top + r.height / 2;
    var root = el.getRootNode();
    var hit = (root.elementFromPoint ? root : doc).elementFromPoint(x, y);
    if (!hit) return fail('not_clickable', { ref: ref });
    if (!covers(el, hit)) {
      return fail('covered', {
        ref: ref,
        by: { tag: hit.tagName.toLowerCase(), id: hit.id || '', text: clean(hit.textContent).slice(0, 80) }
      });
    }
    var ev = { bubbles: true, cancelable: true, view: win, clientX: x, clientY: y };
    el.dispatchEvent(new win.MouseEvent('mousedown', ev));
    el.dispatchEvent(new win.MouseEvent('mouseup', ev));
    el.dispatchEvent(new win.MouseEvent('click', ev));
    return { ok: true, ref: ref, x: Math.round(x), y: Math.round(y) };
  }

  if (action === 'type') {
    var text = String(o.text == null ? '' : o.text);
    var tag = el.tagName;
    var readback;
    if (el.focus) el.focus();
    if (el.isContentEditable) {
      el.textContent = text;
      el.dispatchEvent(new win.InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
      readback = el.textContent;
    } else if (tag === 'INPUT' || tag === 'TEXTAREA') {
      var t = (el.type || '').toLowerCase();
      if (tag === 'INPUT' && ['checkbox', 'radio', 'button', 'submit', 'reset', 'image', 'range', 'color', 'file'].indexOf(t) !== -1) {
        return fail('not_typable', { ref: ref });
      }
      var proto = tag === 'INPUT' ? win.HTMLInputElement.prototype : win.HTMLTextAreaElement.prototype;
      Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, text);
      el.dispatchEvent(new win.Event('input', { bubbles: true }));
      el.dispatchEvent(new win.Event('change', { bubbles: true }));
      readback = el.value;
    } else {
      return fail('not_typable', { ref: ref });
    }
    if (isSensitive(el)) readback = 'hidden';
    return { ok: true, ref: ref, value: readback };
  }

  if (action === 'press') {
    var key = String(o.key || '');
    if (!key) return fail('no_key', { ref: ref });
    if (el.focus) el.focus();
    var KEYS = {
      Enter: ['Enter', 13], Escape: ['Escape', 27], Tab: ['Tab', 9], Backspace: ['Backspace', 8],
      ArrowUp: ['ArrowUp', 38], ArrowDown: ['ArrowDown', 40], ArrowLeft: ['ArrowLeft', 37], ArrowRight: ['ArrowRight', 39],
      ' ': ['Space', 32]
    };
    var meta = KEYS[key] || [key.length === 1 ? 'Key' + key.toUpperCase() : key, key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0];
    var init = { key: key, code: meta[0], keyCode: meta[1], which: meta[1], bubbles: true, cancelable: true };
    var down = new win.KeyboardEvent('keydown', init);
    el.dispatchEvent(down);
    var typed = new win.KeyboardEvent('keypress', init);
    if (!down.defaultPrevented) el.dispatchEvent(typed);
    el.dispatchEvent(new win.KeyboardEvent('keyup', init));
    var stopped = down.defaultPrevented || typed.defaultPrevented; // the page took the key itself
    var how = 'key';
    if (!stopped && key === 'Enter') {
      var pageTag = el.tagName;
      var pageType = pageTag === 'INPUT' ? (el.type || 'text').toLowerCase() : '';
      var isButtonLike = pageTag === 'BUTTON' || pageTag === 'A' || (pageTag === 'INPUT' && ['button', 'submit', 'reset', 'image'].indexOf(pageType) !== -1);
      var isTextField = (pageTag === 'INPUT' && ['button', 'submit', 'reset', 'image', 'checkbox', 'radio', 'range', 'color', 'file'].indexOf(pageType) === -1) || pageTag === 'TEXTAREA' || !!el.isContentEditable;
      if (isButtonLike) {
        el.click();
        how = 'click';
      } else if (pageTag === 'INPUT' && el.form) {
        // A synthetic key event does not run the browser's implicit form submission; do what it would have done.
        // The default button is the form's first submit button, one tied to it by a form attribute included.
        var submitter = null;
        var controls = el.getRootNode().querySelectorAll('button,input');
        for (var i = 0; i < controls.length; i++) {
          var b = controls[i];
          if (b.form === el.form && (b.type === 'submit' || b.type === 'image')) { submitter = b; break; }
        }
        // A disabled default button means the browser submits nothing; it does not try the next button.
        if (!submitter || !submitter.matches(':disabled')) {
          if (typeof el.form.requestSubmit === 'function') {
            if (submitter) el.form.requestSubmit(submitter); else el.form.requestSubmit();
          } else {
            el.form.submit();
          }
          how = 'submit';
        }
      } else if (isTextField) {
        how = 'key';
      }
    } else if (!stopped && key === ' ' && (el.tagName === 'BUTTON' || el.tagName === 'A')) {
      el.click();
      how = 'click';
    }
    return { ok: true, ref: ref, key: key, how: how };
  }

  if (action === 'scroll') {
    el.scrollIntoView({ block: 'center', inline: 'center' });
    var dy = Number(o.dy) || 0;
    if (dy) {
      if (el.scrollHeight > el.clientHeight + 1) el.scrollBy(0, dy);
      else win.scrollBy(0, dy);
    }
    return { ok: true, ref: ref, scrollY: win.scrollY };
  }

  return fail('bad_action', { action: String(action) });
})()
