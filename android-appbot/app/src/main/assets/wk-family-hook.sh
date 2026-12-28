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
# AGY'S ENVELOPE: agy sends {modelName, stepIdx, conversationId, artifactDirectoryPath, workspacePaths, transcriptPath,
# toolCall:{name, args}} and no tool_name (captured live). Only the call is judged: the envelope names agy's own folders on
# every call, so judging it would refuse harmless calls and would vouch for a path the call itself has no right to.
# FIRST-TASK PROOF: a command carrying wk-first-task-proof-ID is refused and one line is written to wk-hook-proof.log.

FAM="$1"
MODE="$2"
GATE="$3"
WORK="$4"
MAX_JUDGED=16384

# answer allow|deny REASON -- prints the family's answer and exits 0. REASON is sanitised for a JSON string.
answer() {
  R=$(printf '%s' "$2" | tr -d '"\\\r\n')
  if [ "$FAM" = codex ]; then
    printf '{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"%s","permissionDecisionReason":"%s"}}\n' "$1" "$R"
  else
    printf '{"decision":"%s","reason":"%s"}\n' "$1" "$R"
  fi
  exit 0
}
deny() { answer deny "wk-family-hook: $1"; }

# jdec: decode the JSON string escapes of $IN into $D (\" \\ \/ \n \t \r and \uXXXX below 0x80). Non-ASCII \u is kept
# as its literal text, which no sensitive-name check can match, so a hidden name must be ASCII to pass.
jdec() {
  D=""
  R="$IN"
  while :; do
    case "$R" in
      *\\*)
        P="${R%%\\*}"
        D="$D$P"
        R="${R#*\\}"
        C="${R%"${R#?}"}"
        R="${R#?}"
        case "$C" in
          n) D="$D
" ;;
          t) D="$D	" ;;
          r) ;;
          '"') D="$D\"" ;;
          \\) D="$D\\" ;;
          /) D="$D/" ;;
          u)
            H="${R%"${R#????}"}"
            R="${R#????}"
            case "$H" in
              00[0-7][0-9a-fA-F]) V=$((0x$H)); D="$D$(printf "\\$(printf '%03o' "$V")")" ;;
              *) D="$D\\u$H" ;;
            esac ;;
          *) D="$D\\$C" ;;
        esac ;;
      *) D="$D$R"; return 0 ;;
    esac
  done
}

# jraw KEY: V is the raw JSON string (still escaped) of KEY in $IN, N the number of times KEY occurs as a key. A key whose
# value is not a string leaves BADV=1.
jraw() {
  V=""; N=0; BADV=0
  S="$IN"
  while :; do
    case "$S" in *"\"$1\""*) S="${S#*"\"$1\""}" ;; *) return 0 ;; esac
    T="${S#"${S%%[![:space:]]*}"}"
    case "$T" in :*) ;; *) continue ;; esac
    N=$((N + 1))
    T="${T#:}"; T="${T#"${T%%[![:space:]]*}"}"
    case "$T" in \"*) T="${T#\"}" ;; *) BADV=1; continue ;; esac
    V=""
    while :; do
      case "$T" in *\"*) ;; *) BADV=1; break ;; esac
      P="${T%%\"*}"; T="${T#*\"}"
      V="$V$P"
      # an odd number of backslashes before the quote means the quote belongs to the string
      B="${P##*[!\\]}"
      if [ $((${#B} % 2)) -eq 1 ]; then V="$V\""; else break; fi
    done
    S="$T"
  done
}

# jobj KEY: O is the raw text of the object that is the value of KEY in $IN; returns 1 when there is none.
jobj() {
  O=""
  T="$IN"
  while :; do
    case "$T" in *"\"$1\""*) T="${T#*"\"$1\""}" ;; *) return 1 ;; esac
    T="${T#"${T%%[![:space:]]*}"}"
    case "$T" in :*) T="${T#:}"; break ;; esac
  done
  T="${T#"${T%%[![:space:]]*}"}"
  case "$T" in \{*) ;; *) return 1 ;; esac
  DEPTH=0
  MARK='["{}]' # kept in a variable: a bare } would close the expansion below
  while :; do
    case "$T" in *[\"{}]*) ;; *) O=""; return 1 ;; esac
    P="${T%%$MARK*}"
    T="${T#"$P"}"
    C="${T%"${T#?}"}"
    T="${T#?}"
    O="$O$P$C"
    case "$C" in
      \{) DEPTH=$((DEPTH + 1)) ;;
      \})
        DEPTH=$((DEPTH - 1))
        [ "$DEPTH" -gt 0 ] || return 0 ;;
      *)
        # a string: a brace in it is text, and a quote after an odd number of backslashes belongs to it
        while :; do
          case "$T" in *\"*) ;; *) O=""; return 1 ;; esac
          P="${T%%\"*}"; T="${T#*\"}"
          O="$O$P\""
          B="${P##*[!\\]}"
          [ $((${#B} % 2)) -eq 1 ] || break
        done ;;
    esac
  done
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

# 1a. agy's envelope: keep the call alone, in the one shape the steps below read
case "$FAM:$IN" in
  agy:*'"toolCall"'*)
    case "$IN" in *'"tool_name"'*) deny "both toolCall and tool_name in the payload (fail closed)" ;; esac
    [ "${#IN}" -le $((MAX_JUDGED * 2)) ] || deny "payload over 32 KB, too large to judge (fail closed)"
    jobj toolCall || deny "toolCall is not an object (fail closed)"
    IN="$O"
    ARGS="{}"
    REST="$IN"
    if jobj args; then
      ARGS="$O"
      REST="${IN%%"$ARGS"*}${IN#*"$ARGS"}"
    fi
    IN="$REST"
    jraw name
    [ "$N$BADV" = 10 ] && [ -n "$V" ] || deny "toolCall without exactly one name (fail closed)"
    IN="{\"tool_name\":\"$V\",\"tool_input\":$ARGS}" ;;
esac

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

# 2. the tool name (the first tool_name string) decides the class
TOOL=""
case "$IN" in
  *'"tool_name"'*)
    R="${IN#*\"tool_name\"}"
    R="${R#*:}"
    R="${R#"${R%%[![:space:]]*}"}"
    case "$R" in \"*) R="${R#\"}"; TOOL="${R%%\"*}" ;; esac ;;
esac
[ -n "$TOOL" ] || deny "no tool_name in the payload (fail closed)"
TL=$(printf '%s' "$TOOL" | tr 'A-Z' 'a-z')
case "$TL" in
  read|read_file|view_file|read_url_content|search_web|grep|grep_search|glob|ls|list_dir|list_directory|list_permissions)
    KIND=read ;;
  bash|run_command|run_shell_command|shell|shell_command|exec|exec_command|write|write_file|write_to_file|create_file|edit|edit_file|replace|replace_file_content|multi_replace_file_content|multiedit|notebookedit|apply_patch)
    KIND=write ;;
  *) deny "tool $TOOL is neither read-only nor gated (fail closed)" ;;
esac

# 3. the decoded text: a write or command over the judged size is refused, a read is judged on its raw text
SIZE=${#IN}
if [ "$SIZE" -le "$MAX_JUDGED" ]; then
  jdec
elif [ "$KIND" = write ]; then
  deny "$TOOL payload over 16 KB, too large to judge (fail closed)"
else
  D="$IN"
fi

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
G="$IN"
case "$TL" in
  bash|run_command|run_shell_command|shell|shell_command|exec|exec_command)
    jraw command; CN=$N; CV="$V"; CB=$BADV
    jraw CommandLine
    [ $((CN + N)) -eq 1 ] && [ "$CB$BADV" = 00 ] || deny "$TOOL without exactly one command text (fail closed)"
    [ "$N" -eq 1 ] && CV="$V"
    [ -n "$CV" ] || deny "$TOOL with an empty command (fail closed)"
    G="{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"$CV\"}}" ;;
  *)
    jraw file_path
    if [ "$N" -eq 0 ]; then
      jraw TargetFile
      [ "$BADV" = 0 ] || deny "$TOOL with a target that is not text (fail closed)"
      [ "$N" -eq 0 ] || G="{\"tool_name\":\"Write\",\"tool_input\":{\"file_path\":\"$V\"}}"
    fi ;;
esac
rungate "$G"
case "$RC" in
  0) answer allow "allowed by the shell gate" ;;
  2)
    L="${OUT%%
*}"
    [ -n "$L" ] || L="refused by the shell gate"
    deny "$L" ;;
  124) deny "shell gate timed out (fail closed)" ;;
  *) deny "shell gate crashed, rc $RC (fail closed)" ;;
esac
