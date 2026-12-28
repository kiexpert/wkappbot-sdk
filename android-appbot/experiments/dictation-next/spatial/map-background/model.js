/* Review-only presentation contract. No microphone/sensor input, capture, persistence or network. */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.AcousticMap = factory();
})(globalThis, function () {
  'use strict';
  const SCHEMA = 'acoustic-map-review-v1';
  const BOX = Object.freeze({ left: 28, top: 74, right: 332, bottom: 535 });
  const SCALE = 33; // screen units/metre; fixed for the whole demo
  const ORIGIN = Object.freeze({ x: 180, y: 302 });
  // Presentation-only example gates, not calibrated Fold5 localization confidence.
  const LIMIT = Object.freeze({ ageMs: 500, skewMs: 100, pose: .75, association: .65,
    bearing: .55, xy: .75, z: .85, xyErrorM: 1.5, xyzErrorM: .75 });
  const finite = Number.isFinite;
  const prob = v => finite(v) && v >= 0 && v <= 1;
  const nonempty = v => typeof v === 'string' && v.length > 0 && v.length <= 80;
  const fresh = (now, at) => finite(now) && finite(at) && now >= at && now - at <= LIMIT.ageMs;
  const inside = p => p.x >= BOX.left && p.x <= BOX.right && p.y >= BOX.top && p.y <= BOX.bottom;
  function floor(x, y) { return { x: ORIGIN.x + SCALE * x, y: ORIGIN.y - SCALE * y }; }
  function elevated(x, y, z) {
    const p = floor(x, y);
    return { x: p.x, y: p.y - SCALE * .62 * z };
  }
  function opacity(confidence) {
    // Alpha increases monotonically; cap preserves text contrast on either light/dark surface.
    return .12 + .36 * Math.max(0, Math.min(1, confidence));
  }
  function validPose(frame) {
    const p = frame.pose;
    return frame.schema === SCHEMA && finite(frame.nowMs) && p && p.calibrated === true &&
      nonempty(p.frameId) && nonempty(p.calibrationId) && nonempty(p.clockId) &&
      fresh(frame.nowMs, p.timestampMs) && prob(p.confidence) && p.confidence >= LIMIT.pose &&
      finite(p.x) && finite(p.y) && finite(p.yaw) && inside(floor(p.x, p.y));
  }
  function validObservation(frame, obs) {
    const p = frame.pose;
    return obs && nonempty(obs.trackId) && obs.frameId === p.frameId &&
      obs.calibrationId === p.calibrationId && obs.clockId === p.clockId &&
      fresh(frame.nowMs, obs.timestampMs) && Math.abs(obs.timestampMs - p.timestampMs) <= LIMIT.skewMs &&
      prob(obs.associationConfidence) && obs.associationConfidence >= LIMIT.association;
  }
  function edge(origin, angle) {
    const dx = Math.cos(angle), dy = -Math.sin(angle);
    const tx = dx > 1e-9 ? (BOX.right - origin.x) / dx : dx < -1e-9 ? (BOX.left - origin.x) / dx : Infinity;
    const ty = dy > 1e-9 ? (BOX.bottom - origin.y) / dy : dy < -1e-9 ? (BOX.top - origin.y) / dy : Infinity;
    const t = Math.min(tx, ty);
    return finite(t) && t > 0 ? { x: origin.x + dx * t, y: origin.y + dy * t } : null;
  }
  function position(frame, obs, phone) {
    if (!validObservation(frame, obs)) return null;
    const motion = obs.motion === 'static' || obs.motion === 'moving' ? obs.motion : 'unknown';
    const baseConfidence = Math.min(frame.pose.confidence, obs.associationConfidence);
    const pos = obs.position;
    if (pos && pos.worldCoordinates === true && pos.xyValidated === true &&
      finite(pos.x) && finite(pos.y) && prob(pos.xyConfidence) && pos.xyConfidence >= LIMIT.xy &&
      finite(pos.xyErrorM) && pos.xyErrorM >= 0 && pos.xyErrorM <= LIMIT.xyErrorM) {
      const foot = floor(pos.x, pos.y);
      if (inside(foot)) {
        const xyConfidence = Math.min(baseConfidence, pos.xyConfidence);
        // A z number alone cannot manufacture a 3D point. Both dimensions and a calibrated
        // uncertainty estimate must be supplied; missing/failed z leaves a verified floor point.
        if (pos.xyzValidated === true && finite(pos.z) && pos.z >= 0 && prob(pos.zConfidence) &&
          pos.zConfidence >= LIMIT.z && xyConfidence >= LIMIT.xy &&
          finite(pos.xyzErrorM) && pos.xyzErrorM >= 0 && pos.xyzErrorM <= LIMIT.xyzErrorM &&
          pos.xyErrorM <= LIMIT.xyzErrorM) {
          const point = elevated(pos.x, pos.y, pos.z);
          if (inside(point)) return { trackId: obs.trackId, kind: 'xyz', motion, foot, point,
            radius: SCALE * pos.xyzErrorM, confidence: Math.min(xyConfidence, pos.zConfidence),
            alpha: opacity(Math.min(xyConfidence, pos.zConfidence)) };
        }
        return { trackId: obs.trackId, kind: 'xy', motion, foot, point: foot,
          radius: SCALE * pos.xyErrorM, confidence: xyConfidence, alpha: opacity(xyConfidence) };
      }
    }
    // Bearing-only is a ray, never a dot at an arbitrary fabricated distance.
    const b = obs.bearing;
    if (b && b.branchResolved === true && finite(b.localRadians) && Math.abs(b.localRadians) <= Math.PI &&
      prob(b.confidence) && b.confidence >= LIMIT.bearing) {
      const angle = b.localRadians + frame.pose.yaw;
      const point = edge(phone, angle);
      if (point) {
        const confidence = Math.min(baseConfidence, b.confidence);
        return { trackId: obs.trackId, kind: 'bearing', motion, origin: phone, point, confidence, alpha: opacity(confidence) };
      }
    }
    return null;
  }
  function project(frame) {
    if (!frame || !validPose(frame)) return { status: 'pose-unavailable', phone: null, marks: [], hidden: 0 };
    const phone = floor(frame.pose.x, frame.pose.y);
    const all = Array.isArray(frame.observations) ? frame.observations : [];
    // Scope to this exact map frame; duplicate/ambiguous track keys do not become extra dots.
    const counts = new Map();
    for (const obs of all) if (obs && nonempty(obs.trackId)) counts.set(obs.trackId, (counts.get(obs.trackId) || 0) + 1);
    const marks = all.filter(obs => obs && counts.get(obs.trackId) === 1)
      .map(obs => position(frame, obs, phone)).filter(Boolean);
    return { status: 'ready', phone: { ...phone, yaw: frame.pose.yaw }, marks, hidden: all.length - marks.length };
  }
  function wrap(rad) { return Math.atan2(Math.sin(rad), Math.cos(rad)); }
  // Deterministic invented geometry; never a claimed sound localization result or real-world distance.
  function fixture(step, calibrated = true) {
    const t = Math.max(0, Math.min(60, Math.trunc(step))) / 10;
    const timestampMs = Math.round(t * 1000);
    const common = { frameId: 'synthetic-map-1', calibrationId: 'synthetic-calibration-1', clockId: 'synthetic-clock-1', timestampMs };
    const pose = { ...common, calibrated, confidence: .98,
      x: .45 * Math.sin(t * 2.3), y: .30 * Math.cos(t * 3.1), yaw: .95 * Math.sin(t * 3.4) };
    const src = (trackId, motion, fields) => ({ ...common, trackId, motion, associationConfidence: .96, ...fields });
    return { schema: SCHEMA, nowMs: timestampMs, pose, observations: [
      src('fixture-a', 'static', { position: { worldCoordinates: true, xyValidated: true, xyzValidated: true,
        x: -2.1, y: 3.1, z: 1.65, xyConfidence: .96, zConfidence: .94, xyErrorM: .22, xyzErrorM: .34 } }),
      src('fixture-b', 'static', { position: { worldCoordinates: true, xyValidated: true, xyzValidated: false,
        x: 2.45, y: 1.15, xyConfidence: .80, xyErrorM: .72 } }),
      src('fixture-c', 'moving', { position: { worldCoordinates: true, xyValidated: true, xyzValidated: true,
        x: -2.7 + .63 * t, y: -2.4 + .25 * Math.sin(t), z: .92,
        xyConfidence: .93, zConfidence: .88, xyErrorM: .4, xyzErrorM: .55 } }),
      src('fixture-d', 'unknown', { bearing: { localRadians: wrap(-.2 - pose.yaw), branchResolved: true, confidence: .59 } }),
      src('fixture-e', 'unknown', { bearing: { localRadians: 1, branchResolved: false, confidence: .96 } }),
    ] };
  }
  return Object.freeze({ SCHEMA, BOX, SCALE, ORIGIN, LIMIT, floor, elevated, opacity, project, fixture });
});
