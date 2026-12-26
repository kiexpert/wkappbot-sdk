#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 ]] || exit 2
dep=$1;mkdir -p "$dep"
fetch() { local path="$1" hash="$2" dest="$3"; curl --proto '=https' --tlsv1.2 --fail --silent --show-error --location --retry 2 --max-time 180 "https://repo.maven.apache.org/maven2/$path" --output "$dest"; printf '%s  %s\n' "$hash" "$dest" | sha256sum -c -; }
for version in kotlin-compiler-embeddable:2.0.20:a3604bf350c8bcce27102158bbb383fa4d1814bc486aaed59f278eada51ff6ad kotlin-reflect:1.6.10:3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203 kotlin-script-runtime:2.0.20:fe97002a6798f7207564648919d6eeccfb338b95dc04b48886d856655bc64a4e kotlin-stdlib:2.0.20:fb169596659a518357c4b2c16f43dc75ab1c4980565ed4b4a317a050e5e39006; do
 IFS=: read -r artifact ver hash <<< "$version";file="$artifact-$ver.jar";fetch "org/jetbrains/kotlin/$artifact/$ver/$file" "$hash" "$dep/$file"
done
fetch org/jetbrains/annotations/13.0/annotations-13.0.jar ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478 "$dep/annotations-13.0.jar"
fetch org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.6.4/kotlinx-coroutines-core-jvm-1.6.4.jar c24c8bb27bb320c4a93871501a7e5e0c61607638907b197aef675513d4c820be "$dep/kotlinx-coroutines-core-jvm-1.6.4.jar"
fetch org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d "$dep/trove4j-1.0.20200330.jar"
root=$(git rev-parse --show-toplevel);src="$root/android-appbot/app/src/main/java/kr/kivilab/appbot/ui/DeferredRecognitionQueue.kt";onset="$root/android-appbot/experiments/dictation-next/rank15-onset"
printf '%s  %s\n' a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4 "$src" e78b33fd96b3837525f0ea31efe90b55c5c856e8451d8a7cc6aa3f5132bcb528 "$onset/Rank15BandOnset.kt" 71c496839c5bc4507ec378deee5a34dd0d3ce5a1a10cfbf21ce8beef0ad2e5ca "$onset/Extract.kt" | sha256sum -c -
java -cp "$dep/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -Werror -no-stdlib -no-reflect -classpath "$dep/kotlin-stdlib-2.0.20.jar" -d "$dep/extract.jar" "$onset/Extract.kt" "$onset/Rank15BandOnset.kt" "$src"
g++ -std=c++17 -O3 -Wall -Wextra -Werror -shared -fPIC dtw.cpp -o "$dep/dtw.so"
