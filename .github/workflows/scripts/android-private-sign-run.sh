#!/usr/bin/env bash
# The two security-relevant halves of the private signing job, as a script so a selftest can prove the order.
#   gate: secrets present, inputs well-formed, approval recorded. Touches no key material.
#   sign: decodes the keystore, signs, checks the signer, encrypts. Refuses to start without the secrets again.
set -euo pipefail
if [[ $# -eq 0 ]]; then echo "usage: $0 gate|sign (environment-driven; see the private-sign workflow)"; exit 0; fi
mode="$1"
need_secrets() { [[ -n "${KS:-}" && -n "${KP:-}" ]] || { echo "::error::appbot-private-sign has no ANDROID_RELEASE_KEYSTORE / ANDROID_RELEASE_KEY_PASSWORD. Owner decision pending; nothing was signed."; exit 1; }; }
case "$mode" in
  gate)
    need_secrets
    [[ "${RUN_ID:-}" =~ ^[0-9]+$ && "${APK_SHA:-}" =~ ^[a-f0-9]{64}$ ]] || { echo "::error::malformed inputs"; exit 1; }
    [[ "${RECIP:-}" =~ ^age1[a-z0-9]{58}$ ]] || { echo "::error::owner_age_recipient must be an age public key (age1...)"; exit 1; }
    bash "$(dirname "$0")/android-private-sign-approve.sh" "${APPROVAL_FILE:?}" "$RUN_ID" "$APK_SHA" "$RECIP"
    ;;
  sign)
    need_secrets
    : "${BUILD_TOOLS:?}" "${UNSIGNED_APK:?}" "${RECIP:?}" "${BASELINE_SIGNER_SHA256:?}" "${WORK:?}"
    printf '%s' "$KS" | base64 -d > "$WORK/release.keystore"
    trap 'rm -f "$WORK/release.keystore" "$WORK/appbot-signed.apk"' EXIT
    "$BUILD_TOOLS/zipalign" -c 4 "$UNSIGNED_APK"
    signed="$WORK/appbot-signed.apk"
    "$BUILD_TOOLS/apksigner" sign --ks "$WORK/release.keystore" --ks-key-alias release \
      --ks-pass env:KP --key-pass env:KP --out "$signed" "$UNSIGNED_APK"
    out="$("$BUILD_TOOLS/apksigner" verify --print-certs "$signed")"
    digest="$(sed -n 's/.*Signer #1 certificate SHA-256 digest: //p' <<< "$out" | head -n 1)"
    [[ "$digest" == "$BASELINE_SIGNER_SHA256" ]] || { echo "::error::signed APK signer differs from the last released APK; nothing delivered"; exit 1; }
    mkdir -p "$WORK/deliver"
    age -r "$RECIP" -o "$WORK/deliver/appbot-signed.apk.age" "$signed"
    echo "signed APK SHA-256 (plaintext, to compare after the owner decrypts):"
    sha256sum "$signed"
    ;;
  *) echo "unknown mode" >&2; exit 2;;
esac
