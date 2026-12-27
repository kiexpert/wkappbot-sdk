package kr.kivilab.appbot

/**
 * Refuses a browser screenshot while a sensitive field is on the page: a password field, a one-time-code
 * field, a payment card field, or a cross-origin frame whose address is a login, auth, checkout or payment page.
 *
 * [PROBE] runs just before the capture and answers only true or false; it never reads a field value.
 */
object SensitivePage {
    const val PROBE: String = """(function () {
  var PATH = /(login|signin|auth|checkout|payment)/i;
  function visible(el) {
    var r = el.getBoundingClientRect();
    if (!(r.width > 0 && r.height > 0)) return false;
    var cs = getComputedStyle(el);
    return cs.visibility !== 'hidden' && cs.display !== 'none';
  }
  function sensitiveInput(el) {
    if (el.disabled || !visible(el)) return false;
    if (el.type === 'password') return true;
    // a show button turns a password field into plain text, so its name and label count too
    var names = ['name', 'id', 'aria-label', 'placeholder'].map(function (a) { return el.getAttribute(a) || ''; });
    if (el.labels && el.labels.length) names.push(el.labels[0].textContent);
    if (el.type === 'text' && /passw|passcode|pwd|\uBE44\uBC00\uBC88\uD638|\uC554\uD638/i.test(names.join(' '))) return true;
    var tokens = (el.getAttribute('autocomplete') || '').toLowerCase().split(/\s+/);
    for (var i = 0; i < tokens.length; i++) {
      var t = tokens[i];
      if (t === 'current-password' || t === 'new-password' || t === 'one-time-code' || t.indexOf('cc-') === 0) return true;
    }
    return false;
  }
  function scan(root) {
    var all = root.querySelectorAll('*');
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      if (el.tagName === 'INPUT' && sensitiveInput(el)) return true;
      if (el.shadowRoot && scan(el.shadowRoot)) return true;
      if (el.tagName === 'IFRAME') {
        var doc = null;
        try { doc = el.contentDocument; } catch (e) { doc = null; }
        if (doc) {
          if (scan(doc)) return true;
        } else if (visible(el)) {
          var src = el.getAttribute('src') || '';
          var u = null;
          try { u = new URL(src, document.baseURI); } catch (e) { u = null; }
          if (u && u.origin !== location.origin && PATH.test(u.pathname)) return true;
        }
      }
    }
    return false;
  }
  return scan(document);
})()
"""

    const val REFUSAL_SENSITIVE: String =
        "A sensitive field (password, one-time code or card) is on this page, so the screenshot is refused. " +
        "Call browser_need_human so the owner fills that field himself, then call browser_screenshot again."

    const val REFUSAL_UNKNOWN: String =
        "The page could not be checked for a sensitive field, so the screenshot is refused. " +
        "Call browser_need_human so the owner looks at the page himself."

    /**
     * [result] is the JSON text the page answered (the probe answers "true" or "false").
     * Returns null when the screenshot may proceed, or the refusal message when it may not.
     * Any other answer (null, an error, an empty or unexpected value) refuses.
     */
    fun refusal(result: String?): String? = when (result?.trim()) {
        "false" -> null
        "true" -> REFUSAL_SENSITIVE
        else -> REFUSAL_UNKNOWN
    }
}
