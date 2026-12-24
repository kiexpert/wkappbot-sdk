#!/usr/bin/env bash
# Packs an UNPUBLISHED wkappbot-code candidate from one ref of the target repo (found by npm-find-target.sh),
# through the same scrub + public-safety mask + scan gate as npm-publish-wkappbot-code.yml. Publishes nothing.
# The log is public and the target is private: no tool output of the build is printed, only counts and versions.
# Env: REPO, TOK (from npm-find-target.sh), KIH_REF, OUT (folder for the gated tarballs), GITHUB_OUTPUT.
set -u
if [ -z "${KIH_REF:-}${OUT:-}${TOK:-}" ]; then   # script self-test: nothing is cloned or built
  bash -n "$0" || exit 1; echo "self-test OK: syntax only (no ref given, nothing cloned)"; exit 0
fi
: "${REPO:?}" "${TOK:?}" "${KIH_REF:?}" "${OUT:?}" "${RUNNER_TEMP:?}"
die() { echo "::error::candidate pack: $*"; exit 1; }
printf '%s' "$KIH_REF" | grep -qE '^[A-Za-z0-9][A-Za-z0-9._/-]*$' || die "ref has characters that are not allowed"
SDK="$PWD"; W="$RUNNER_TEMP/cand"; rm -rf "$W" "$OUT"; mkdir -p "$W/x" "$OUT"

git clone -q --depth 1 --filter=blob:none --sparse "https://x-access-token:${TOK}@github.com/${REPO}.git" "$W/src" > /dev/null 2>&1 || die "clone failed"
git -C "$W/src" fetch -q --depth 1 origin "$KIH_REF" > /dev/null 2>&1 || die "the ref '$KIH_REF' was not found"
git -C "$W/src" checkout -q FETCH_HEAD > /dev/null 2>&1 || die "checkout failed"
git -C "$W/src" sparse-checkout disable > /dev/null 2>&1 || die "full checkout failed"
echo "ref $KIH_REF at $(git -C "$W/src" rev-parse --short=10 HEAD)"

if [ -f "$W/src/wkappbot-code/package.json" ]; then d=wkappbot-code; else d=appbot-code; fi
[ -f "$W/src/$d/package.json" ] || die "no package folder at this ref"
cd "$W/src/$d" || die "no package folder"
node -e '
  const fs=require("fs"); const p=JSON.parse(fs.readFileSync("package.json","utf8"));
  delete p.private;
  p.repository={type:"git",url:"git+https://github.com/"+process.env.GITHUB_REPOSITORY+".git"};
  p.homepage="https://github.com/"+process.env.GITHUB_REPOSITORY;
  p.publishConfig={access:"public"};
  fs.writeFileSync("package.json",JSON.stringify(p,null,2)+"\n");' || die "package.json rewrite failed"
rm -f ./*.tgz
npm pack -s > /dev/null 2>&1 || die "npm pack failed"
tar -xzf ./*.tgz -C "$W/x" || die "unpack failed"
rm -f ./*.tgz
SCRUB=$(sed -n "s/^SCRUB='\\(.*\\)'$/\\1/p" ../tools/wk-harness-min-copy.sh)
[ -n "$SCRUB" ] || die "scrub pattern not found: nothing shipped"
hits=$(grep -r -i -E -l -- "$SCRUB" "$W/x" | wc -l | tr -d ' ')
echo "SCRUB GATE hits=$hits"
[ "$hits" = 0 ] || die "scrub gate failed: nothing shipped"
for f in wk-harness-min.tar.gz wk-harness-min.tar.gz.sha256 version.json install.sh; do
  [ -s "$W/x/package/harness/$f" ] || die "the harness is not baked into the package: nothing shipped"
done
python3 -I "$SDK/scripts/public-safety-mask.py" "$W/x" > "$W/mask.log" 2>&1 || die "public-safety mask failed"
grep -m1 -E '^PUBLIC-MASK files=' "$W/mask.log"
bash "$SDK/scripts/public-safety-scan.sh" "$W/x" > "$W/scan.log" 2>&1; rc=$?
grep -m1 -E '^PUBLIC-SAFETY HITS ' "$W/scan.log"
[ "$rc" = 0 ] || die "public-safety scan failed: nothing shipped"
(cd "$W/x/package" && npm pack -s --ignore-scripts --pack-destination "$OUT" > /dev/null 2>&1) || die "repack failed"
VER="$(node -p 'require(process.argv[1]).version' "$W/x/package/package.json")"
CV="$(node -e '
  const o=require(process.argv[1]).optionalDependencies||{};
  const v=[...new Set(Object.entries(o).filter(([k])=>k.startsWith("wkappbot-core-")).map(([,x])=>x))];
  if(v.length>1)process.exit(3); process.stdout.write((v[0]||"").replace(/^[^0-9]/,""))' "$W/x/package/package.json")" || die "core versions disagree"
echo "candidate wkappbot-code $VER, core ${CV:-none declared}; on the registry: $(npm view "wkappbot-code@$VER" version > /dev/null 2>&1 && echo yes || echo no)"

# Core packages the registry does not carry yet are built the way the publish road builds them.
missing=0
if [ -n "$CV" ]; then
  for p in linux-x64 darwin-arm64 darwin-x64 win32-x64; do npm view "wkappbot-core-$p@$CV" version > /dev/null 2>&1 || missing=$((missing + 1)); done
fi
echo "core packages missing from the registry: $missing"
if [ "$missing" != 0 ] && [ -f scripts/make-core-pkgs.mjs ]; then
  mkdir -p "$W/core-src" "$OUT/core" "$W/core-scan"
  if node scripts/make-core-pkgs.mjs "$W/core-src" --core-version "$CV" > "$W/core.log" 2>&1; then
    for p in linux-x64 darwin-arm64 darwin-x64 win32-x64; do
      c="$W/core-src/wkappbot-core-$p"; [ -f "$c/package.json" ] || die "core package $p was not built"
      (cd "$c" && npm pack -s --pack-destination "$OUT/core" > /dev/null 2>&1) || die "core package $p did not pack"
    done
    for t in "$OUT"/core/*.tgz; do
      x="$W/core-x/$(basename "$t" .tgz)"; mkdir -p "$x"; tar -xzf "$t" -C "$x"
      (cd "$x" && find . -type f \( -name '*.json' -o -name '*.md' -o -name '*.txt' -o -name 'LICENSE*' -o -name '*.js' -o -name '*.mjs' -o -name '*.cmd' -o -name '*.sh' \) -print0 | xargs -0 -r cp --parents -t "$W/core-scan") || true
    done
    bash "$SDK/scripts/public-safety-scan.sh" "$W/core-scan" > "$W/scan.log" 2>&1 || die "public-safety scan of the core packages failed"
  else
    echo "::warning::core packages could not be built (core $CV); the legs take the core from the SDK release"
  fi
fi

# what a user gets on the day: releases/latest (the declared core's own release may lack the shell), and the one before it
tags="$(gh api "repos/$GITHUB_REPOSITORY/releases?per_page=100" --jq '.[].tag_name' | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+-sdk$' | sort -V)"
tag="$(gh api "repos/$GITHUB_REPOSITORY/releases/latest" --jq .tag_name)"
prev="$(printf '%s\n' "$tags" | grep -x -B1 "$tag" | head -1)"
echo "release $tag (previous $prev)"
# the newest core kih's own bin/ holds, as the publish gate reads it (G2)
kc=""
for k in "$W"/src/bin/linux-x64/*; do
  [ -f "$k" ] || continue; chmod +x "$k"
  v="$("$k" --version 2>&1 | tr -d '\r' | grep -m1 -oE '^wkappbot v[0-9]+\.[0-9]+\.[0-9]+' | sed 's/^wkappbot v//')"; [ -n "$v" ] || continue
  if [ -z "$kc" ] || [ "$(printf '%s\n%s\n' "$kc" "$v" | sort -V | tail -1)" = "$v" ]; then kc="$v"; fi
done
echo "kih bin core: ${kc:-unknown}"
{ echo "kih_core=$kc"; echo "ver=$VER"; echo "core=$CV"; echo "release_tag=$tag"; echo "prev_tag=$prev"; } >> "$GITHUB_OUTPUT"
