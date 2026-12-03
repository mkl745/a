#!/usr/bin/env bash
# run-logged.sh <name> <command...>: runs the command, tees output to $RUNNER_TEMP/logs/<name>.log and,
# on failure, publishes the last lines as ::error annotations (readable through the checks API
# even when the full log is not accessible).
set -uo pipefail
name=$1; shift
mkdir -p "${RUNNER_TEMP:-/tmp}/logs"
log="${RUNNER_TEMP:-/tmp}/logs/$name.log"
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" != 0 ]; then
  tail -n 120 "$log" | grep -v '^\s*$' | tail -n 90 | split -l 30 --filter='python3 -c "
import sys
body = sys.stdin.read().replace(\"%\", \"%25\").replace(\"\r\", \"\").replace(\"\n\", \"%0A\")
print(\"::error title='"$name"' (exit '"$status"')::\" + body)
"' -
fi
exit "$status"
