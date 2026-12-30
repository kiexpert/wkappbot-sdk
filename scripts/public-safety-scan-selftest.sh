#!/usr/bin/env bash
# Red rows for public-safety-scan.sh with made-up values: each must be refused by its rule, and no value printed.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0; total=0
row() { # name, file name, content, wanted rule ("" = must pass), made-up value that must not be printed
  total=$((total+1)); rm -rf "$tmp/d"; mkdir -p "$tmp/d"; printf '%s\n' "$3" > "$tmp/d/$2"
  out="$(bash "$here/public-safety-scan.sh" "$tmp/d" 2>&1)"; rc=$?
  if [ -z "$4" ]; then want_rc=0; found=0; else want_rc=1; found=0; printf '%s' "$out" | grep -q " $4\$" || found=1; fi
  if [ "$rc" = "$want_rc" ] && [ "$found" = 0 ] && { [ -z "$5" ] || ! printf '%s' "$out" | grep -qF "$5"; }; then
    pass=$((pass+1)); echo "PASS $1"; else echo "FAIL $1 (rc $rc)"; fi
}
for id in headhunter-mail-manager mail-send-review-gate naver-mail-sync-daily naver-mail-sync-daily-howto portal-site-tool-contract willkim-schedule wk-gg-main-script; do
  row "owner-only file $id" "$id.skill.json" '{"steps":[]}' owner-only-id ""
  row "owner-only id $id" other.skill.json "{\"id\": \"$id\"}" owner-only-id ""
done
row "private skill" a.skill.json '{"id":"a","private": true}' private-skill ""
made="Zz9""madeup""Value7"
row "credential in a step" a.skill.json "{\"steps\":[\"set MAIL_PASSWORD=$made first\"]}" credential "$made"
row "credential quoted" a.skill.json "{\"steps\":[\"API_KEY=\\\"$made\\\"\"]}" credential "$made"
row "credential PIN" a.skill.json "{\"steps\":[\"PIN=$made\"]}" credential "$made"
for c in "2099""가단""1234567" "2099""부해 ""999" "2099""다""99999" "2099""guhap""99999" "2099""/gahap/""99999" "2099""ah""99999" "2099""아""99999"; do
  row "case number (${#c} chars)" a.skill.json "{\"steps\":[\"see $c\"]}" case-number "$c"
done
row "years and counts are not case numbers" a.skill.json '{"steps":["2026 도 3 times","2026년 다 100","2026 ahead 1000","2026-ah-1"]}' "" ""
row "a variable's name in a constant passes" a.js 'const API_KEY = "MADE_UP_ENV_NAME";' "" ""
for v in "Made_Up""Value_X" "made_up""_value_77" "MADEUPVALUE""77X" "MADE_UP""_value" "MADE_UP""_NAME-x9"; do
  row "still refused: ${v:0:4}.. (${#v} chars)" a.js "const API_KEY = \"$v\";" credential "$v"
done
mail="nobody""@""made-up.example"
row "email is named, not printed" a.skill.json "{\"steps\":[\"write $mail\"]}" email "$mail"
row "placeholders and variables pass" a.skill.json '{"steps":["GH_TOKEN=$TOKEN","API_KEY=<your key>","SECRET_KEY=your-key-here","KEY=VALUE","CLIENT_SECRET=GOCSPX-..."]}' "" ""
# Shapes that are code or nobody's address pass; a real-looking address or key in the same file does not.
row "reserved domains and ssh remotes pass" a.js "$(printf '%s\n' "a""@""example.com b""@""sub.example.org c""@""made.invalid d""@""test.local e""@""made.test" "git""@""github.com:o/r.git git""@""gitlab.com:o/r.git")" "" ""
for m in "nobody""@""example.com.made-up.net" "nobody""@""notexample.com" "git""@""made-up.example" "nobody""@""github.com"; do
  row "still an address (${#m} chars)" a.js "write $m" email "$m"
done
row "PATH and PATTERN names, calls and regex literals pass" a.py "$(printf '%s\n' 'OUT_PATH = "/tmp/made-up-file"' 'SKILL_PATH_RE = /made\/[a-z]+/i;' 'MY_PATTERN = "made-up-words"' '_TOKEN = re.compile(r"x")' 'const TOKEN_RE = /tok_[A-Za-z0-9]{20,}/g;' 'API_KEY = loadTheKey()')" "" ""
for v in "SECRETKEY=$made" "AUTH_TOKENS=$made" "MYTOKEN=$made" "MY_PAT=$made" "MY_PAT_2=$made" "PASSWORD=\"$made(x)\"" "API_KEY=/$made" "API_KEY=$made.tail"; do
  row "still a credential: ${v%%=*} (${#v} chars)" a.py "$v" credential "$made"
done
pack() { # archive name, inner file content; leaves $tmp/d holding the archive
  rm -rf "$tmp/d" "$tmp/s"; mkdir -p "$tmp/d" "$tmp/s/sub"; printf '%s\n' "$2" > "$tmp/s/sub/in.txt"
  case "$1" in
    *.zip) (cd "$tmp/s" && python3 -I -c 'import sys,zipfile; zipfile.ZipFile(sys.argv[1],"w",zipfile.ZIP_DEFLATED).write("sub/in.txt")' "$tmp/d/$1") ;;
    *) tar -czf "$tmp/d/$1" -C "$tmp/s" . ;;
  esac
}
archive_row() { # name, wanted rc, wanted output line ("" = none)
  total=$((total+1)); out="$(bash "$here/public-safety-scan.sh" "$tmp/d" 2>&1)"; rc=$?
  if [ "$rc" = "$2" ] && { [ -z "$3" ] || printf '%s\n' "$out" | grep -qxF "$3"; } && ! printf '%s' "$out" | grep -qF "$mail"; then
    pass=$((pass+1)); echo "PASS $1"; else echo "FAIL $1 (rc $rc)"; fi
}
for a in p.tar.gz p.tgz p.zip; do
  pack "$a" "write $mail"; archive_row "private marker inside $a is refused" 1 "HIT $tmp/d/$a!sub/in.txt:1 email"
  pack "$a" "nothing here"; archive_row "clean $a passes" 0 "PUBLIC-SAFETY HITS 0"
  printf 'not an archive\n' > "$tmp/d/$a"; archive_row "broken $a is refused" 1 "HIT $tmp/d/$a archive-unreadable"
done
pack in.tar.gz "write $mail"; mv "$tmp/d/in.tar.gz" "$tmp/s/"; rm -rf "$tmp/s/sub"; tar -czf "$tmp/d/out.tgz" -C "$tmp/s" in.tar.gz
archive_row "an archive inside an archive is opened" 1 "HIT $tmp/d/out.tgz!in.tar.gz!sub/in.txt:1 email"
for x in js py; do
  pack p.tar.gz ""; rm "$tmp/s/sub/in.txt"
  printf '%s\n' "const who = \"$mail\";" "API_KEY = \"$made\"" > "$tmp/s/sub/in.$x"; tar -czf "$tmp/d/p.tar.gz" -C "$tmp/s" .
  archive_row "a real-looking address in a .$x inside a tar.gz is refused" 1 "HIT $tmp/d/p.tar.gz!sub/in.$x:1 email"
  archive_row "a real-looking key in a .$x inside a tar.gz is refused" 1 "HIT $tmp/d/p.tar.gz!sub/in.$x:2 credential"
done
echo "PUBLIC-SAFETY SELFTEST $pass/$total"
[ "$pass" = "$total" ]
