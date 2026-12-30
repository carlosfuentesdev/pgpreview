#!/usr/bin/env bash
# Compares the merge commit of the pull request with its base, and runs the preview.
set -euo pipefail
work="$RUNNER_TEMP/pgpreview"
java=$(cat "$work/java")

# The first parent of the merge commit is the exact base it was merged with. base.sha can be newer.
base=$(git cat-file -p HEAD | sed -n 's/^parent //p' | head -n 1)
if [ "$(git cat-file -p HEAD | grep -c '^parent ')" -lt 2 ]; then base="$BASE_SHA"; fi
if [ -z "$base" ]; then
  echo "::error title=pgpreview::There is no base to compare with. Run this on the pull_request event."
  exit 2
fi
if ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  auth=$(printf 'x-access-token:%s' "$TOKEN" | base64 | tr -d '\n')
  echo "::add-mask::$auth"
  # Through the environment, so that the token is not in the list of processes. The empty value drops
  # the header that actions/checkout leaves by default: GitHub answers 400 if it gets two.
  header="http.$GITHUB_SERVER_URL/.extraheader"
  GIT_CONFIG_COUNT=2 GIT_CONFIG_KEY_0="$header" GIT_CONFIG_VALUE_0='' \
    GIT_CONFIG_KEY_1="$header" GIT_CONFIG_VALUE_1="AUTHORIZATION: basic $auth" \
    git -c credential.helper= fetch --quiet --no-tags --depth=1 "$GITHUB_SERVER_URL/$GITHUB_REPOSITORY.git" "$base"
fi
rm -rf "$work/base"
git worktree prune
git -c core.hooksPath=/dev/null worktree add --quiet --detach "$work/base" "$base"

args=(run --base "$work/base" --head "$GITHUB_WORKSPACE" --report "$work/report/pgpreview.json" --markdown "$work/summary.md")
if [ "$CONFIG" != .pgpreview.yml ]; then args+=(--config "$CONFIG"); fi
if [ -n "$INPUT_LANGUAGE" ]; then args+=(--language "$INPUT_LANGUAGE"); fi
if [ "$UNDO" = true ]; then args+=(--undo "$work/undo.sql"); fi
code=0
env -u TOKEN "$java" --enable-native-access=ALL-UNNAMED -jar "$work/pgpreview.jar" "${args[@]}" || code=$?
git worktree remove --force "$work/base"
if [ -f "$work/summary.md" ]; then cat "$work/summary.md" >> "$GITHUB_STEP_SUMMARY"; fi
# 1 means that the migration has a problem: the comment goes first and the job fails later.
if [ "$code" -ge 2 ]; then exit "$code"; fi
