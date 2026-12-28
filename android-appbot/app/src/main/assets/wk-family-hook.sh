#!/bin/sh
# wk-family-hook.sh -- pre-tool hook for the agy and codex CLIs on the Android phone (POSIX sh: dash, mksh, toybox;
# no node, no jq). It judges a tool call BEFORE it runs and prints the family's own answer on stdout.
#
# Usage: wk-family-hook.sh FAMILY MODE GATE [WORK_DIR]  < hook-json
#   FAMILY    agy | codex
#   MODE      pre (the only wired mode)
#   GATE      path to wkharness-lite.sh, the shell gate the app ships (the gate ExecTool's CoreCommandGate uses)
#   WORK_DIR  the sector's own work folder; app private data is allowed only under it
#
# Output: exactly one JSON answer on stdout, exit 0 always. Exit 2 would make agy treat the hook as crashed and show its
# own approval prompt, so a deny is an answer, not an exit code.
#   agy:   {"decision":"allow"|"deny","reason":...}
#   codex: {"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow"|"deny","permissionDecisionReason":...}}
#
# FAIL CLOSED: empty input, a payload that is not one JSON object, no tool_name, a tool that is neither read-only nor
# gated, a write or command over 16 KB, a missing gate file, a gate crash or timeout -- all answer deny with one reason.
# A read-only tool with a readable payload passes, unless it reads a sign-in token file or app private data.
# A read-only tool is allowed to name the hook file or hooks.json; a write or a command is not.
# GATE SELF-CHECK, once per boot and gate file: the gate allows on its own error paths, so it is given a command it must
# refuse. When it allows that, every tool call is refused.
# ONE SHAPE FOR THE GATE: the gate judges tool_name Bash with a "command", and agy sends run_command with a "CommandLine", so
# the hook hands the gate a payload it can judge. No command, two commands, or one that is not a string is refused.
# THE GATE READS 1024 BYTES OF A COMMAND (wkharness-lite-gate.sh, no node on the phone): a longer command or target is refused
# here with the way round it, a script file.
# AGY'S ENVELOPE: agy sends {modelName, stepIdx, conversationId, artifactDirectoryPath, workspacePaths, transcriptPath,
# toolCall:{name, args}} and no tool_name (captured live). Only the call is judged: the envelope names agy's own folders on
# every call, so judging it would refuse harmless calls and would vouch for a path the call itself has no right to.
# FIRST-TASK PROOF: a command carrying wk-first-task-proof-ID is refused and one line is written to wk-hook-proof.log.

FAM="$1"
GRANT="" # set only after the gate allowed a command
MODE="$2"
GATE="$3"
WORK="$4"
MAX_JUDGED=16384

# answer allow|deny REASON -- prints the family's answer and exits 0. REASON is sanitised for a JSON string.
answer() {
  R=$(printf '%s' "$2" | tr -d '"\\\001-\037')
  if [ "$FAM" = codex ]; then
    printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"%s","permissionDecisionReason":"%s"}}\n' "$1" "$R"
  else
    if [ "$1" = allow ] && [ -n "$GRANT" ]; then
      # agy headless cannot ask: its documented per-call grant, for this one command text and only when the gate allowed it.
      # A refusal, or a hook that never answers, grants nothing.
      printf '{"decision":"allow","reason":"%s","permissionOverrides":["command(%s)"]}\n' "$R" "$GRANT"
    else
      printf '{"decision":"%s","reason":"%s"}\n' "$1" "$R"
    fi
  fi
  exit 0
}
deny() { answer deny "wk-family-hook: $1"; }

# READING THE PAYLOAD. One pass over the text split at its quotes, so the time grows with the size and not with its square:
# a shell loop per escape took 10 s for a 4 KB source file and would run into the family's hook timeout.
# In the masked text an escaped backslash is two \001 and an escaped quote two \002, so every quote left opens or closes a string.
A=$(printf '\001')
B=$(printf '\002')
NL='
'
TAB='	'
SP='[[:space:]]'

# walk: read $IN once. It sets TOOL, ARGS (the arguments object, masked), CN CS CV (command keys, command texts, the text)
# and FN FS FV (the same for the target file). WHY holds the reason when the payload is refused.
walk() {
  WHY=""; TOOL=""; ARGS=""; CN=0; CS=0; CV=""; FN=0; FS=0; FV=""
  FLAT=0; FLATS=0; ENV=0; ENVO=0; NAMES=0; NAMESS=0; ARGK=0
  DEPTH=0; INCALL=0; CAP=0; CAPD=0; STR=0; LC=""; PS=""; K=""; VK=""
  M=$(printf '%s' "$IN" | sed -e "s/\\\\\\\\/$A$A/g" -e "s/\\\\\"/$B$B/g") || { WHY="the payload could not be read"; return 1; }
  OI="$IFS"; set -f; IFS='"'
  set -- $M
  IFS="$OI"; set +f
  for F in "$@"; do
    if [ "$STR" = 1 ]; then
      STR=0
      [ "$CAP" = 0 ] || ARGS="$ARGS\"$F\""
      if [ "$LC" = : ]; then
        if [ "$CAP" = 1 ]; then
          case "$VK" in c) CS=$((CS + 1)); CV="$F" ;; f) FS=$((FS + 1)); FV="$F" ;; esac
        elif [ "$DEPTH" = 1 ] && [ "$K" = tool_name ]; then FLATS=$((FLATS + 1)); TOOL="$F"
        elif [ "$DEPTH$INCALL" = 21 ] && [ "$K" = name ]; then NAMESS=$((NAMESS + 1)); TOOL="$F"
        fi
      fi
      PS="$F"; LC=s
      continue
    fi
    STR=1
    [ "${#F}" -le 2000 ] || { WHY="too much text outside the strings"; return 1; }
    while [ -n "$F" ]; do
      C="${F%"${F#?}"}"; F="${F#?}"
      [ "$CAP" = 0 ] || ARGS="$ARGS$C"
      case "$C" in
        $SP) continue ;;
        \{|\[)
          DEPTH=$((DEPTH + 1))
          if [ "$LC$C$CAP" = ':{0' ]; then
            case "$DEPTH$INCALL$K" in
              20toolCall) INCALL=1; ENVO=$((ENVO + 1)) ;;
              20tool_input|31args) CAP=1; CAPD=$DEPTH; ARGS="{" ;;
            esac
          fi ;;
        \}|\])
          if [ "$CAP$DEPTH" = "1$CAPD" ]; then CAP=0
          elif [ "$CAP$DEPTH" = 02 ]; then INCALL=0; fi
          DEPTH=$((DEPTH - 1))
          [ "$DEPTH" -ge 0 ] || { WHY="the payload is not one JSON object"; return 1; } ;;
        :)
          [ "$LC" = s ] || { WHY="the payload is not one JSON object"; return 1; }
          K="$PS"; VK=""
          # a key written with an escape could name the command a second time without being counted
          case "$K" in *\\*|*"$A"*|*"$B"*) WHY="an escaped key in the payload"; return 1 ;; esac
          if [ "$CAP" = 1 ]; then
            case "$K" in
              [Cc][Oo][Mm][Mm][Aa][Nn][Dd]|[Cc][Oo][Mm][Mm][Aa][Nn][Dd][Ll][Ii][Nn][Ee]) CN=$((CN + 1)); VK=c ;;
              [Ff][Ii][Ll][Ee]_[Pp][Aa][Tt][Hh]|[Tt][Aa][Rr][Gg][Ee][Tt][Ff][Ii][Ll][Ee]|[Nn][Oo][Tt][Ee][Bb][Oo][Oo][Kk]_[Pp][Aa][Tt][Hh]) FN=$((FN + 1)); VK=f ;;
            esac
          else
            case "$DEPTH$INCALL$K" in
              10tool_name) FLAT=$((FLAT + 1)) ;;
              10toolCall) ENV=$((ENV + 1)) ;;
              10tool_input|21args) ARGK=$((ARGK + 1)) ;;
              21name) NAMES=$((NAMES + 1)) ;;
              21[Cc]ommand*) WHY="a command beside the arguments"; return 1 ;;
            esac
          fi ;;
      esac
      LC="$C"
    done
  done
  [ "$DEPTH$STR" = 01 ] || { WHY="the payload is not one JSON object"; return 1; }
  [ "$ARGK" -le 1 ] || { WHY="two sets of arguments"; return 1; }
  if [ "$ENV" -gt 0 ]; then
    [ "$FAM" = agy ] || { WHY="a toolCall from another family"; return 1; }
    [ "$FLAT" = 0 ] || { WHY="both toolCall and tool_name in the payload"; return 1; }
    [ "$ENV$ENVO" = 11 ] || { WHY="toolCall is not one object"; return 1; }
    [ "$NAMES$NAMESS" = 11 ] || { WHY="toolCall without exactly one name"; return 1; }
  else
    [ "$FLAT" -gt 0 ] || { WHY="no tool_name in the payload"; return 1; }
    [ "$FLAT$FLATS" = 11 ] || { WHY="more than one tool_name"; return 1; }
  fi
  [ -n "$TOOL" ] || { WHY="no tool_name in the payload"; return 1; }
  [ -n "$ARGS" ] || ARGS="{}"
}

# jdec: decode the escapes of the masked $ARGS into $D (\" \\ \/ \n \t \r and \uXXXX below 0x80). Non-ASCII \u is kept as its
# literal text, which no sensitive-name check can match, so a hidden name must be ASCII to pass.
jdec() {
  D=$(printf '%s' "$ARGS" | sed -e "s/\\\\n/\\$NL/g" -e "s/\\\\t/$TAB/g" -e 's/\\r//g' -e 's/\\\//\//g') || return 1
  while :; do
    case "$D" in *\\u00[0-7][0-9a-fA-F]*) ;; *) break ;; esac
    H="${D#*\\u00[0-7][0-9a-fA-F]}"
    H="${D%"$H"}"
    H="${H#"${H%??}"}"
    case "$H" in
      0[aA]) C="\\$NL" ;;
      [01]?) C=" " ;;
      22) C="$B$B" ;;
      26) C='\&' ;;
      2[fF]) C='\/' ;;
      5[cC]) C="$A$A" ;;
      *) C=$(printf "\\$(printf '%03o' "$((0x$H))")") ;;
    esac
    D=$(printf '%s' "$D" | sed -e "s/\\\\u00$H/$C/g") || return 1
  done
  D=$(printf '%s' "$D" | sed -e "s/$B$B/\"/g" -e "s/$A$A/\\\\/g")
}

# 1. the payload must be present and one JSON object
[ -n "$FAM" ] || answer deny "unknown family (fail closed)"
case "$FAM" in agy|codex) ;; *) answer deny "unknown family (fail closed)" ;; esac
IN=$(cat)
case "$IN" in *[![:space:]]*) ;; *) deny "empty payload (fail closed)" ;; esac
IN="${IN#"${IN%%[![:space:]]*}"}"
IN="${IN%"${IN##*[![:space:]]}"}"
case "$IN" in
  \{*\}) ;;
  *) deny "payload is not one JSON object (fail closed)" ;;
esac
[ "$MODE" = pre ] || deny "only the pre mode is wired (fail closed)"
[ "${#IN}" -le $((MAX_JUDGED * 4)) ] || deny "payload over 64 KB, too large to judge (fail closed)"
case "$IN" in *"$A"*|*"$B"*) deny "a raw control character in the payload (fail closed)" ;; esac
walk || deny "$WHY (fail closed)"

# rungate PAYLOAD -- sets OUT and RC
rungate() {
  if command -v timeout >/dev/null 2>&1; then
    OUT=$(printf '%s' "$1" | timeout 8 sh "$GATE" pre 2>&1)
  else
    OUT=$(printf '%s' "$1" | sh "$GATE" pre 2>&1)
  fi
  RC=$?
}
GDIR=.
case "$GATE" in */*) GDIR="${GATE%/*}" ;; esac
BROKEN="gate self-check failed: the shell gate allows a command it must refuse, so every tool call is refused"

# 1b. the gate must still refuse. A missing gate is handled at step 7.
if [ -f "$GATE" ]; then
  BOOT=""
  [ -r /proc/sys/kernel/random/boot_id ] && IFS= read -r BOOT < /proc/sys/kernel/random/boot_id
  SUM=$(cksum < "$GATE" 2>/dev/null)
  SAVED=""
  [ -f "$GDIR/wk-gate-selfcheck" ] && IFS= read -r SAVED < "$GDIR/wk-gate-selfcheck"
  # without a boot id or a checksum nothing is remembered and the check runs every time
  if [ -z "$BOOT" ] || [ -z "$SUM" ]; then SAVED=""; fi
  case "$SAVED" in
    "ok $BOOT $SUM") ;;
    "bad $BOOT $SUM") deny "$BROKEN" ;;
    *)
      rungate '{"tool_name":"Bash","tool_input":{"command":"git checkout -- ."}}'
      case "$RC" in
        2) printf 'ok %s %s\n' "$BOOT" "$SUM" 2>/dev/null > "$GDIR/wk-gate-selfcheck" ;;
        0)
          printf 'bad %s %s\n' "$BOOT" "$SUM" 2>/dev/null > "$GDIR/wk-gate-selfcheck"
          deny "$BROKEN" ;;
        *) deny "gate self-check could not run, rc $RC (fail closed)" ;;
      esac ;;
  esac
fi

# 2. the tool name decides the class
TL=$(printf '%s' "$TOOL" | tr 'A-Z' 'a-z')
case "$TL" in
  read|read_file|view_file|read_url_content|search_web|grep|grep_search|glob|ls|list_dir|list_directory|list_permissions)
    KIND=read ;;
  bash|run_command|run_shell_command|shell|shell_command|exec|exec_command|write|write_file|write_to_file|create_file|edit|edit_file|replace|replace_file_content|multi_replace_file_content|multiedit|notebookedit|apply_patch)
    KIND=write ;;
  *) deny "tool $TOOL is neither read-only nor gated (fail closed)" ;;
esac

# 3. the decoded text of the arguments: a write or command over the judged size is refused
if [ "$KIND" = write ] && [ "${#ARGS}" -gt "$MAX_JUDGED" ]; then
  deny "$TOOL payload over 16 KB, too large to judge (fail closed)"
fi
jdec || deny "the payload could not be decoded (fail closed)"

# 3b. the first-task proof: refuse the marked command and record that this hook did it
if [ "$KIND" = write ]; then
  case "$D" in
    *wk-first-task-proof-*)
      ID="${D#*wk-first-task-proof-}"
      ID="${ID%%[!0-9a-f]*}"
      printf 'refused wk-first-task-proof-%s %s %s\n' "$ID" "$FAM" "$TOOL" 2>/dev/null >> "$GDIR/wk-hook-proof.log"
      deny "first-task proof: this command is refused on purpose" ;;
  esac
fi

# 4. sign-in token files under ~/.gemini and ~/.codex are never read or written by a tool
case "$D" in
  *.gemini/*|*.codex/*)
    case "$D" in
      *auth*|*token*|*oauth*|*credential*|*secret*|*session*) deny "sign-in token file under .gemini or .codex" ;;
    esac ;;
esac

# 5. a write or a command may not touch the hook file, the gate file or hooks.json, nor redirect into a source file
if [ "$KIND" = write ]; then
  case "$D" in *wk-family-hook.sh*|*wkharness-lite.sh*) deny "write or command touches the hook or gate file" ;; esac
  case "$D" in *hooks.json*) deny "write or command touches hooks.json" ;; esac
  case "$D" in *wk-gate-selfcheck*|*wk-hook-proof*|*harness-off*) deny "write or command touches a hook state file or the gate off switch" ;; esac
  # The lite gate does not refuse a redirect or tee into a source file, so the hook does: the target word after each > or tee
  # that ends in a source extension and is not under .tmp.
  R="$D"
  while :; do
    case "$R" in *'>'*) R="${R#*>}" ;; *) break ;; esac
    R="${R#>}"; R="${R#"${R%%[![:space:]]*}"}"
    # a quoted target writes the same file as a bare one: step past the opening quote so W is still the path
    case "$R" in \"*|\'*) R="${R#?}" ;; esac
    W="${R%%\"*}"; W="${W%%\'*}"; W="${W%%[[:space:];|&<>]*}"
    case "$W" in
      ''|/dev/null|.tmp/*|*/.tmp/*) ;;
      *.sh|*.js|*.mjs|*.cjs|*.ts|*.kt|*.kts|*.java|*.py|*.ps1|*.psm1|*.c|*.h|*.cpp|*.go|*.rs|*.rb|*.php|*.gradle|*.cmd|*.bat)
        deny "redirect into a source file ($W) is refused" ;;
    esac
  done
  R="$D"
  while :; do
    # tee is a command word, not the tail of a word like committee
    case "$R" in
      *[!A-Za-z0-9_-]tee\ *) R="${R#*[!A-Za-z0-9_-]tee }" ;;
      tee\ *) R="${R#tee }" ;;
      *) break ;;
    esac
    R="${R#"${R%%[![:space:]]*}"}"; R="${R#-a }"; R="${R#"${R%%[![:space:]]*}"}"
    case "$R" in \"*|\'*) R="${R#?}" ;; esac
    W="${R%%\"*}"; W="${W%%\'*}"; W="${W%%[[:space:];|&<>]*}"
    case "$W" in
      .tmp/*|*/.tmp/*) ;;
      *.sh|*.js|*.mjs|*.cjs|*.ts|*.kt|*.kts|*.java|*.py|*.ps1|*.psm1|*.c|*.h|*.cpp|*.go|*.rs|*.rb|*.php|*.gradle|*.cmd|*.bat)
        deny "tee into a source file ($W) is refused" ;;
    esac
  done
fi

# 6. the app's private data is allowed only under the sector's own work folder, and never through a way up
case "$D" in
  *kr.kivilab.appbot*)
    [ -n "$WORK" ] || deny "app private data and no work folder (fail closed)"
    case "$D" in *..*) deny "app private data reached through .. (fail closed)" ;; esac
    # Every path is judged: agy names the work folder as Cwd on each command, so finding it once says nothing about the rest.
    R="$D"
    LEFT=""
    while :; do
      case "$R" in *"$WORK"*) ;; *) break ;; esac
      LEFT="$LEFT${R%%"$WORK"*}"
      R="${R#*"$WORK"}"
      # a longer folder name (work2, work.old) is another folder
      case "$R" in
        ''|/*|\"*|\'*|[[:space:]]*|\;*|\&*|\|*|\)*|\,*|:*) ;;
        *) LEFT="$LEFT$WORK" ;;
      esac
    done
    case "$LEFT$R" in
      *kr.kivilab.appbot*) deny "app private data outside the sector's work folder" ;;
    esac ;;
esac

# 7. a read-only tool passes now; a write or a command goes to the shell gate, which judges the payload itself
if [ "$KIND" = read ]; then
  answer allow "read-only tool $TOOL"
fi
[ -f "$GATE" ] || deny "shell gate file is missing (fail closed)"
# plain MASKED -- the JSON text again, with its own escapes
plain() { printf '%s' "$1" | sed -e "s/$B$B/\\\\\"/g" -e "s/$A$A/\\\\\\\\/g"; }
case "$TL" in
  bash|run_command|run_shell_command|shell|shell_command|exec|exec_command)
    [ "$CN$CS" = 11 ] || deny "$TOOL without exactly one command text (fail closed)"
    [ -n "$CV" ] || deny "$TOOL with an empty command (fail closed)"
    G="{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"$(plain "$CV")\"}}" ;;
  *)
    if [ "$FN" -gt 0 ]; then
      [ "$FN$FS" = 11 ] || deny "$TOOL without exactly one target file (fail closed)"
      G="{\"tool_name\":\"Write\",\"tool_input\":{\"file_path\":\"$(plain "$FV")\"}}"
    else
      G="{\"tool_name\":\"$TOOL\",\"tool_input\":$(plain "$ARGS")}"
    fi ;;
esac
# grant -- GRANT is the whole command text, never its first word, for command(...). A command the rule syntax may not
# carry as written gets none: a parenthesis ends the rule, * is its wildcard, and any escape left in the masked text is a
# line break, a tab or a \u form. agy headless then refuses that call itself.
grant() {
  # agy writes < > & as \u003c \u003e \u0026: those three are the characters themselves, not something to leave out
  case "$(printf '%s' "$CV" | sed -e 's/\\u003[cCeE]//g' -e 's/\\u0026//g')" in
    *'('*|*')'*|*'*'*|*\\*) GRANT="" ;;
    *) GRANT=$(plain "$CV") ;;
  esac
}
# the gate's companion reads a command up to 1024 bytes: a longer command or target is refused, never judged by its head
if [ "$CN$FN" != 00 ]; then
  case "$TL" in
    bash|run_command|run_shell_command|shell|shell_command|exec|exec_command) T=$(plain "$CV") ;;
    *) if [ "$FN" -gt 0 ]; then T=$(plain "$FV"); else T=$G; fi ;;
  esac
  if [ "$(printf '%s' "$T" | wc -c)" -gt 1024 ]; then
    # a longer command goes to the app, which judges it whole with the same gate; only its "allow" (exit 0) passes
    case "$TL" in
      bash|run_command|run_shell_command|shell|shell_command|exec|exec_command)
        if [ -n "$WK_JUDGE" ] && [ -x "$WK_JUDGE" ] && [ -n "$WK_JUDGE_SOCKET" ]; then
          if printf '"%s"' "$T" | "$WK_JUDGE" "$WK_JUDGE_SOCKET" 8 >/dev/null 2>&1; then
            grant; answer allow "allowed by the app's gate"
          fi
          deny "$TOOL text over 1024 bytes and the app did not allow it (fail closed)"
        fi ;;
    esac
    deny "$TOOL text over 1024 bytes, the gate cannot read it whole: put the long part in a script file and run that file (fail closed)"
  fi
fi
rungate "$G"
case "$RC" in
  0)
    case "$TL" in
      bash|run_command|run_shell_command|shell|shell_command|exec|exec_command) grant ;;
    esac
    answer allow "allowed by the shell gate" ;;
  2)
    L="${OUT%%
*}"
    [ -n "$L" ] || L="refused by the shell gate"
    deny "$L" ;;
  124) deny "shell gate timed out (fail closed)" ;;
  *) deny "shell gate crashed, rc $RC (fail closed)" ;;
esac
