#!/usr/bin/env bash
set -euo pipefail
work="$RUNNER_TEMP/pgpreview"
args=(comment --report "$work/report/pgpreview.json")
if [ -n "$INPUT_LANGUAGE" ]; then args+=(--language "$INPUT_LANGUAGE"); fi
"$(cat "$work/java")" --enable-native-access=ALL-UNNAMED -jar "$work/pgpreview.jar" "${args[@]}"
