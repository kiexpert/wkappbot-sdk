(function () {
  var o = window.__wkSettle || {};
  window.__wkSettle = undefined;
  var quietMs = Math.min(Math.max(Number(o.quietMs) || 0, 0), 5000);
  var minMs = Math.min(Math.max(Number(o.minMs) || 0, 0), 5000);
  var maxMs = Math.min(Math.max(Number(o.maxMs) || 0, quietMs), 10000);
  if (!quietMs && !minMs) return { ok: true, waitedMs: 0, mutations: 0, settled: true };
  return new Promise(function (resolve) {
    var t0 = Date.now();
    var last = t0;
    var mutations = 0;
    var done = false;
    var target = document.documentElement || document.body;
    var mo = null;
    if (typeof MutationObserver === 'function' && target) {
      mo = new MutationObserver(function (list) { mutations += list.length; last = Date.now(); });
      mo.observe(target, { subtree: true, childList: true, attributes: true, characterData: true });
    }
    function finish() {
      if (done) return;
      done = true;
      if (mo) mo.disconnect();
      resolve({ ok: true, waitedMs: Date.now() - t0, mutations: mutations, settled: Date.now() - last >= quietMs });
    }
    function tick() {
      var now = Date.now();
      if (now - t0 >= maxMs) return finish();
      if (now - t0 >= minMs && now - last >= quietMs) return finish();
      setTimeout(tick, 30);
    }
    tick();
  });
})()
