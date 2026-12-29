#!/usr/bin/env bash
# Finds a Java 21 or later and the program that belongs to this version of the action.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work="$RUNNER_TEMP/pgpreview"
mkdir -p "$work/report"

if [ "$GITHUB_EVENT_NAME" = pull_request_target ]; then
  echo "::error title=pgpreview::pull_request_target would run code from the pull request with your secrets. Use pull_request."
  exit 2
fi

java=''
for home in "${JAVA_HOME_25_X64:-}" "${JAVA_HOME_25_ARM64:-}" "${JAVA_HOME_21_X64:-}" "${JAVA_HOME_21_ARM64:-}" "${JAVA_HOME:-}"; do
  if [ -x "$home/bin/java" ]; then
    version=$("$home/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')
    case "$version" in ''|*[!0-9]*) continue ;; esac
    if [ "$version" -ge 21 ]; then java="$home/bin/java"; break; fi
  fi
done
if [ -z "$java" ]; then
  echo "::error title=pgpreview::Java 21 or later is needed. Add actions/setup-java before this step."
  exit 2
fi
printf '%s' "$java" > "$work/java"

if [ -n "$JAR" ]; then
  cp "$JAR" "$work/pgpreview.jar"
else
  read -r version sum < "$here/release.txt"
  if [ -z "${sum:-}" ]; then
    echo "::error title=pgpreview::This commit of the action has no released program. Use a version tag."
    exit 2
  fi
  curl -fsSL --retry 3 --max-time 120 -o "$work/pgpreview.jar" \
    "https://github.com/carlosfuentesdev/pgpreview/releases/download/v$version/pgpreview-cli-$version-all.jar"
  echo "$sum  $work/pgpreview.jar" | sha256sum -c --quiet -
fi
