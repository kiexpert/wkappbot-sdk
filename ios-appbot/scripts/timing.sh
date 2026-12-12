# source this, then: timed "step name" command args...   (appends "name<TAB>seconds" to $TIMING_FILE; prints one line)
TIMING_FILE="${TIMING_FILE:-${RUNNER_TEMP:-/tmp}/timing.tsv}"
timed() { local name="$1"; shift; local t0; t0=$(date +%s); local rc=0; "$@" || rc=$?; local s=$(( $(date +%s) - t0 )); printf '%s\t%s\n' "$name" "$s" >> "$TIMING_FILE"; echo "STEP $name: ${s}s (rc=$rc)"; return $rc; }
timing_table() { echo "TABLE step timing (s)"; echo "| step | seconds | over 3 min |"; echo "|---|---|---|"; awk -F'\t' '{printf "| %s | %s | %s |\n", $1, $2, ($2>180?"YES":"")}' "$TIMING_FILE"; awk -F'\t' '{t+=$2} END {print "total: " t " s"}' "$TIMING_FILE"; }
