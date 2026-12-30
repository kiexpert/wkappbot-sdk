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
echo "PUBLIC-SAFETY SELFTEST $pass/$total"
[ "$pass" = "$total" ]
