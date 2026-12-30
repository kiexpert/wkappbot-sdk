#!/usr/bin/env bash
# Public-safety scan: fail when a public directory holds private markers, email addresses (bot no-reply addresses
# excepted), the owner's home path, a court or labour case number, an owner-only or "private": true skill, or a NAME=value credential.
# A .tar.gz, .tgz or .zip is unpacked and the files inside are scanned (named archive!inner-path); one that cannot be
# unpacked is a hit. Its compressed bytes are not read as text.
# Usage: bash scripts/public-safety-scan.sh [dir]   (default: skills)
set -u
DIR="${1:-skills}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MARKERS="$ROOT/.github/public-safety-markers.txt"
[ -d "$DIR" ] || { echo "public-safety-scan: no such dir: $DIR" >&2; exit 2; }
[ -f "$MARKERS" ] || { echo "public-safety-scan: missing $MARKERS" >&2; exit 2; }

PAT="$(grep -v '^[[:space:]]*#' "$MARKERS" | sed '/^[[:space:]]*$/d' | paste -sd'|')"
EMAIL='[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}'
NOREPLY='(no-?reply|users\.noreply\.github\.com)'
# Not anybody's address: the reserved test domains, and the user of an ssh remote.
RESERVED='^[0-9]+:([^@]*@(([A-Za-z0-9-]+\.)*example\.(com|org|net)|([A-Za-z0-9-]+\.)+(invalid|local|test))|git@(github|gitlab)\.com)$'
HOMEPATH='Users[/\\]+kiexp'
# Skills for the owner alone; they never belong in the public catalog.
OWNER_ONLY='headhunter-mail-manager|mail-send-review-gate|naver-mail-sync-daily|naver-mail-sync-daily-howto|portal-site-tool-contract|willkim-schedule|wk-gg-main-script'
# NAME=value where the name says it is a credential (the secret word a whole part of it: _PAT, not PATH) and the value is not a placeholder, a variable, or as a whole the
# upper-case name of a variable (with an underscore).
CREDENTIAL='(?<![A-Za-z0-9])(?:[A-Z0-9_]*(?:API_?KEY|SECRET_?KEY|_KEY|TOKEN|SECRET|PASSWORD|PASSWD|_PWD|_PIN|_PAT|CREDENTIAL)S?(?![A-Z])[A-Z0-9_]*|PIN|PWD)\s*=\s*\\?["\x27]?(?![\$<%{*]|\.\.\.|xxx|your|redacted|example|placeholder)(?!(?<!["\x27])(?:[A-Za-z_][A-Za-z0-9_]*\.)*[A-Za-z_][A-Za-z0-9_]*\()(?!(?<!["\x27])/(?![/*])(?=[^/\n]*[\\\[(^$*+?|])(?:\\.|\[(?:\\.|[^\]\n])*\]|[^/\\\[\n])+/[dgimsuvy]*[ \t]*(?:[;,).]|$))(?![^\s"\x27]*\.\.\.)(?![A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+(?=[\s"\x27,;|)(\[\]\\]|$))[^\s"\x27,;|)(\[\]\\]{6,}'
# A Korean court or labour case number: year, case mark, serial.
CASE='(?<![0-9])(?:19|20)[0-9]{2}(?: ?(?:가단|가합|가소|고단|고합|고정|구합|구단|카단|카합|차전|드단|드합|하단|하면|개회|타경|타채|부해|부노|차별|교섭) ?[0-9]{1,7}|(?:나|다|노|도|누|두|머|르|므|아|카)[0-9]{3,7}|[ _/-]?(?i:guhap|gudan|gahap|gadan|gaso|godan|gohap|gohab|kahap|kadan|deudan|deuhap|buhae|ah)[ _/-]?[0-9]{3,7})(?![0-9])'

hits=0
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

scan() { # directory, label prefix ("" = name files by their path)
  local f label body inner
  while IFS= read -r -d '' f; do
    label="$f"; [ -z "$2" ] || label="$2${f#"$1"/}"
    case "$(printf '%s' "$f" | tr 'A-Z' 'a-z')" in
      *.tar.gz|*.tgz|*.zip)
        inner="$(mktemp -d "$WORK/a.XXXXXX")"
        if python3 -I "$ROOT/scripts/public-safety-unpack.py" "$f" "$inner"; then scan "$inner" "$label!"
        else echo "HIT $label archive-unreadable"; hits=$((hits+1)); fi
        rm -rf "$inner"; continue ;;
    esac
    # Blank "id"/"app" values for the text rules: they are stable identifiers, never masked.
    # A hit names the file, line and rule only. The matched text is never printed.
    body="$(sed -E 's/("(id|app)"[[:space:]]*:[[:space:]]*")[^"]*"/\1"/g' "$f")"
    report() { while IFS= read -r n; do [ -n "$n" ] || continue; echo "HIT $label:$n $1"; hits=$((hits+1)); done; }
    report marker < <(printf '%s\n' "$body" | grep -niE -e "($PAT)" | cut -d: -f1)
    report home-path < <(printf '%s\n' "$body" | grep -niE -e "$HOMEPATH" | cut -d: -f1)
    report email < <(printf '%s\n' "$body" | grep -noiE -e "$EMAIL" | grep -viE "^[0-9]+:[^:]*$NOREPLY[^:]*\$" | grep -viE "$RESERVED" | cut -d: -f1)
    report private-skill < <(grep -nE '"private"[[:space:]]*:[[:space:]]*true' "$f" | cut -d: -f1)
    report owner-only-id < <({ grep -nE "\"id\"[[:space:]]*:[[:space:]]*\"($OWNER_ONLY)\"" "$f" | cut -d: -f1
      printf '%s' "${f##*/}" | grep -qE "^($OWNER_ONLY)\.skill\.json$" && echo 1; } | sort -u)
    report credential < <(grep -nP "$CREDENTIAL" "$f" | cut -d: -f1)
    report case-number < <(grep -nP "$CASE" "$f" | cut -d: -f1)
  done < <(find "$1" -type f -print0 | sort -z)
}
scan "$DIR" ""

echo "PUBLIC-SAFETY HITS $hits"
[ "$hits" -eq 0 ]
