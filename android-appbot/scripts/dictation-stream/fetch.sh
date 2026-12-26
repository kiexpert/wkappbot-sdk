# Sourced by prepare.sh and host-proof.sh: pinned sherpa-onnx 2.0.4 downloads (Apache-2.0; ships onnxruntime, MIT).
ANDROID_URL=https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/22f01b117cfd3531665f9cde4d0dfc8f30b7905a/sherpa-onnx-v2.0.4-android.tar.bz2
ANDROID_SHA=f8f985fb41ddb1142620189954be8ae19ad3d106511b2334ecb6c3c1a57d8b76
CORE_WHEEL_URL=https://files.pythonhosted.org/packages/eb/49/72fc824414b42d3f0729f9b6ed7f43c1c506b085b0f927f6217ebcbe6c02/sherpa_onnx_core-2.0.4-py3-none-manylinux2014_x86_64.whl
CORE_WHEEL_SHA=085a997fd0d12f1b0dcc98c72dfeed8127be31d88399fb28122c524cb4585698

# No arguments to the caller script = its self-check (the repo's script self-test runs every .sh that way): offline, digests well formed.
pins_ok() {
  [[ "$ANDROID_SHA" =~ ^[a-f0-9]{64}$ && "$CORE_WHEEL_SHA" =~ ^[a-f0-9]{64}$ && "$ANDROID_URL" == https://* && "$CORE_WHEEL_URL" == https://* ]]
}

# fetch URL SHA256 FILE: retried (the hosts rate-limit), and nothing is used unless the digest matches.
fetch() {
  local i
  for i in 1 2 3 4 5 6; do
    curl -sSfL -m 900 -o "$3" "$1" && break
    echo "download failed (try $i): $1" >&2; sleep $((i * 15))
  done
  echo "$2  $3" | sha256sum -c - >/dev/null
}
