#!/usr/bin/env bash
set -euo pipefail
repo="$(pwd)"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
test ! -e /dev/snd
test ! -S "${XDG_RUNTIME_DIR:-/run/user/$UID}/pulse/native"
test ! -S "${XDG_RUNTIME_DIR:-/run/user/$UID}/pipewire-0"
echo "PASS: disposable emulator runner has no host audio device or local audio socket"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Missing official Android SDK}}"
p="$sdk/platforms/android-34/android.jar"
tools="$sdk/build-tools/34.0.0"
if [[ ! -e "$p" || ! -x "$tools/aapt2" ]]; then
  manager="$(command -v sdkmanager || true)"
  if [[ -z "$manager" ]]; then
    for f in "$sdk"/cmdline-tools/*/bin/sdkmanager; do
      if [[ -x "$f" ]]; then manager="$f"; break; fi
    done
  fi
  test -n "$manager"
  "$manager" "platforms;android-34" "build-tools;34.0.0"
fi
mkdir -p "$scratch/classes" "$scratch/dex"
javac --release 17 -Xlint:all -Werror -cp "$p" -d "$scratch/classes" \
  "$repo/qa/existing-card-proof/src/main/java/test/appbot/existingcard/"*.java
jar cf "$scratch/proof.jar" -C "$scratch/classes" .
"$tools/d8" --lib "$p" --min-api 34 --output "$scratch/dex" "$scratch/proof.jar"
"$tools/aapt2" link -I "$p" --manifest "$repo/qa/existing-card-proof/src/main/AndroidManifest.xml" -o "$scratch/unsigned.apk"
zip -q -j "$scratch/unsigned.apk" "$scratch/dex/classes.dex"
"$tools/zipalign" -f 4 "$scratch/unsigned.apk" "$scratch/aligned.apk"
keytool -genkeypair -keystore "$scratch/fixture.jks" -storepass synthetic-fixture -keypass synthetic-fixture \
  -alias fixture -keyalg RSA -keysize 2048 -validity 2 -dname 'CN=Disposable Existing Card Fixture' >/dev/null 2>&1
"$tools/apksigner" sign --ks "$scratch/fixture.jks" --ks-pass pass:synthetic-fixture \
  --out "$scratch/proof.apk" "$scratch/aligned.apk"
"$tools/apksigner" verify "$scratch/proof.apk"
sha256sum "$scratch/proof.apk"
# Do not use -g or pm/appops changes. Runtime permission dialogs are answered through the emulator UI.
adb install "$scratch/proof.apk"
python3 "$repo/qa/existing-card-proof/ui-observe.py"
