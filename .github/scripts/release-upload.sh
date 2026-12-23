#!/usr/bin/env bash
# Upload a build to a GitHub release without ever changing a release that already holds its files.
#   release-upload.sh TAG DIR REQUIRED-NAME...
# DIR holds the files and their SHA256SUMS. The release is COMPLETE when its SHA256SUMS lists every
# REQUIRED-NAME (NAME or NAME.xz) and every line in it matches an asset on the release.
#   complete, REPLACE != true  -> nothing is uploaded (SKIP)
#   empty or incomplete        -> the whole set of this build is uploaded, never one file into another build's set
#   REPLACE=true               -> the whole set is uploaded over the old one (a person asked for it)
# SHA256SUMS is removed first and uploaded last, so it never describes files other than the ones beside it.
# KEEP_UNSUMMED=true (release.yml): a release with NO SHA256SUMS that already has every REQUIRED-NAME is a
# complete one from before there were sums: SKIP too.
# Env: GH_TOKEN, GH_REPO or GITHUB_REPOSITORY, REPLACE, KEEP_UNSUMMED. Run book: docs/platform-release.md
set -euo pipefail
# No arguments = self-test (script-selftest runs every changed script this way): a stand-in gh keeps the
# "release" in a folder, so nothing outside the temp directory is touched.
if [ $# -eq 0 ]; then
  t="$(mktemp -d)"; trap 'rm -rf "$t"' EXIT
  mkdir -p "$t/path" "$t/rel"
  cat > "$t/path/gh" <<'FAKE'
#!/usr/bin/env bash
case "$1 $2" in
  "release view") echo 1 ;;
  "api --paginate") for f in "$FAKE_REL"/*; do [ -f "$f" ] && printf '%s\tsha256:%s\n' "${f##*/}" "$(sha256sum "$f" | cut -d' ' -f1)"; done; true ;;
  "release download") n=""; d=""; while [ $# -gt 0 ]; do case "$1" in -p) n="$2" ;; -D) d="$2" ;; esac; shift; done; mkdir -p "$d"; cp "$FAKE_REL/$n" "$d/" ;;
  "release delete-asset") rm "$FAKE_REL/$4" ;;
  "release upload") shift 3; while [ $# -gt 0 ]; do case "$1" in --repo) shift ;; --clobber) ;; *) cp "$1" "$FAKE_REL/" ;; esac; shift; done ;;
  *) echo "stand-in gh: unexpected $*" >&2; exit 2 ;;
esac
FAKE
  chmod +x "$t/path/gh"
  mk() { rm -rf "$t/$1"; mkdir -p "$t/$1"; echo "$1 one" > "$t/$1/a"; echo "$1 two" > "$t/$1/b.xz"; (cd "$t/$1" && sha256sum a b.xz > SHA256SUMS); }
  run() { PATH="$t/path:$PATH" FAKE_REL="$t/rel" GH_REPO=self/test REPLACE="${REPLACE:-}" KEEP_UNSUMMED="${KEEP_UNSUMMED:-}" bash "$0" tag "$t/$1" a b > "$t/log" 2>&1 || { cat "$t/log"; exit 1; }; }
  check() {  # check CASE BUILD-EXPECTED LOG-WORD
    grep -q "$3" "$t/log" && grep -q "^$2 one" "$t/rel/a" && (cd "$t/rel" && sha256sum -c --quiet SHA256SUMS) || { echo "FAIL $1"; cat "$t/log"; exit 1; }
    echo "ok $1"
  }
  mk A; mk B
  run A; check "empty release is filled" A UPLOADED
  run B; check "complete release is skipped" A SKIP
  rm "$t/rel/b.xz" "$t/rel/SHA256SUMS"; run B; check "partial release gets one whole build" B "not complete"
  echo stray > "$t/rel/b.xz"; run A; check "a file that differs from the sums" A "not complete"
  REPLACE=true run B; check "replace asked" B REPLACE
  rm "$t/rel/SHA256SUMS"; run A   # without KEEP_UNSUMMED this is a partial upload
  check "no sums, not asked to keep" A "not complete"
  rm "$t/rel/SHA256SUMS"; KEEP_UNSUMMED=true run B
  grep -q SKIP "$t/log" && grep -q "^A one" "$t/rel/a" && [ ! -f "$t/rel/SHA256SUMS" ] || { echo "FAIL old release without sums"; cat "$t/log"; exit 1; }
  echo "ok old release without sums is left as it is"
  exit 0
fi

tag="${1:?usage: release-upload.sh TAG DIR REQUIRED-NAME...}"; dir="${2:?DIR}"; shift 2
repo="${GH_REPO:-$GITHUB_REPOSITORY}"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
(cd "$dir" && sha256sum -c --quiet SHA256SUMS)   # this build's own files and sums agree

id="$(gh release view "$tag" --repo "$repo" --json databaseId --jq .databaseId)"   # drafts too
gh api --paginate "repos/$repo/releases/$id/assets" --jq '.[] | select(.state=="uploaded") | "\(.name)\t\(.digest // "")"' > "$work/assets"

held() {  # held NAME -> sha256 of the asset on the release, empty when there is none
  local d; grep -q "^$1	" "$work/assets" || return 0
  d="$(awk -F'\t' -v n="$1" '$1==n {print $2}' "$work/assets")"
  if [ -z "$d" ]; then   # an asset without a digest field: hash the file itself
    gh release download "$tag" --repo "$repo" -p "$1" -D "$work/get" --clobber >&2
    d="$(sha256sum "$work/get/$1" | cut -d' ' -f1)"
  fi
  echo "${d#sha256:}"
}

: > "$work/old"; why=""
if grep -q '^SHA256SUMS	' "$work/assets"; then
  gh release download "$tag" --repo "$repo" -p SHA256SUMS -D "$work" --clobber
  sed -e 's/\r$//' -e 's/ \*/  /' "$work/SHA256SUMS" > "$work/old"
  while read -r sum name; do
    [ "$(held "$name")" = "$sum" ] || why="$why $name does not match SHA256SUMS;"
  done < "$work/old"
  for req in "$@"; do
    awk -v a="$req" -v b="$req.xz" '$2==a || $2==b {f=1} END {exit !f}' "$work/old" || why="$why $req is not listed;"
  done
else
  why=" no SHA256SUMS on the release;"
  if [ "${KEEP_UNSUMMED:-}" = true ]; then
    missing=""; for req in "$@"; do [ -n "$(held "$req")$(held "$req.xz")" ] || missing="$missing $req"; done
    [ -n "$missing" ] || why=""
  fi
fi

if [ -z "$why" ] && [ "${REPLACE:-}" != true ]; then
  echo "::notice::$tag already holds its files: SKIP, nothing uploaded (a manual run with replace=true overwrites)"
  exit 0
elif [ -z "$why" ]; then
  echo "::warning::$tag already holds its files: REPLACE asked by a person, overwriting"
else
  echo "$tag is not complete (${why# }) uploading the whole set of this build"
fi

# The new SHA256SUMS: this build's lines, plus lines for other assets already there that still match their file.
cp "$dir/SHA256SUMS" "$work/new"
while read -r sum name; do
  [ -e "$dir/$name" ] || [ "$(held "$name")" != "$sum" ] || echo "$sum  $name" >> "$work/new"
done < "$work/old"

if grep -q '^SHA256SUMS	' "$work/assets"; then gh release delete-asset "$tag" SHA256SUMS --repo "$repo" --yes; fi
files=(); for f in "$dir"/*; do [ "$(basename "$f")" = SHA256SUMS ] || files+=("$f"); done
gh release upload "$tag" --repo "$repo" "${files[@]}" --clobber
mkdir -p "$work/up"; cp "$work/new" "$work/up/SHA256SUMS"
gh release upload "$tag" --repo "$repo" "$work/up/SHA256SUMS" --clobber
echo "$tag: UPLOADED ${#files[@]} files, then SHA256SUMS"
