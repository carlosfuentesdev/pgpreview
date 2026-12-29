#!/usr/bin/env bash
# What two static linters say about the same files. Coverage only: they answer other questions.
set -euo pipefail
out=$1; shift
mkdir -p bin
curl -fsSL -o bin/squawk https://github.com/sbdchd/squawk/releases/download/v2.77.0/squawk-linux-x64
curl -fsSL -o bin/eugene https://github.com/kaaveland/eugene/releases/download/0.8.5/eugene-x86_64-unknown-linux-musl
sha256sum -c --quiet - <<SUMS
375bf3d208936ea3832a940fbf487f9651d66504b110a8b68cb9619af37d8d77  bin/squawk
ee38a487717de9e83555b1716741f18ecd7bb7023e91da6bc1985da2adae9122  bin/eugene
SUMS
chmod +x bin/*
find "$@" -name 'V*__*.sql' | sort | while read -r f; do
  # Through files: some answers do not fit in an argument.
  bin/squawk --reporter json --pg-version 18 "$f" > squawk.out 2>/dev/null || true
  bin/eugene lint -f json "$f" > eugene.out 2>/dev/null || true
  jq -cn --arg f "$(basename "$f")" --rawfile s squawk.out --rawfile e eugene.out '{file: $f,
    squawk: ($s | try (fromjson | map(.rule_name // .code) | unique) catch null),
    eugene: ($e | try ([fromjson | .. | objects | select(has("id")) | .id] | unique) catch null)}' >> "$out"
done
