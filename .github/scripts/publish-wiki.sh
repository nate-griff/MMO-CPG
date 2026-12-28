#!/usr/bin/env bash
# Usage: publish-wiki.sh <wiki clone URL>. Run from the repository root.
# Publishes docs/wiki/ only if the wiki is still at the commit recorded in
# docs/wiki-source, so edits made on the wiki after the copy are never lost.
set -euo pipefail

url=$1
fail() { echo "::error::$1 Nothing was published."; exit 1; }

[ -f docs/wiki-source ] || fail "docs/wiki-source is missing."
[ -d docs/wiki ] || fail "docs/wiki is missing."
base=$(tr -d '[:space:]' < docs/wiki-source)
[[ $base =~ ^[0-9a-f]{40}$ ]] || fail "docs/wiki-source does not hold a commit id."
[ -z "$(find docs/wiki -type l)" ] || fail "docs/wiki holds a symbolic link."

if [ -n "${GH_TOKEN:-}" ]; then
  # Passed through the environment so the token is never written to disk.
  export GIT_CONFIG_COUNT=1
  export GIT_CONFIG_KEY_0=http.https://github.com/.extraheader
  export GIT_CONFIG_VALUE_0="AUTHORIZATION: basic $(printf 'x-access-token:%s' "$GH_TOKEN" | base64 -w0)"
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git clone -q "$url" "$work/wiki"
head=$(git -C "$work/wiki" rev-parse HEAD)

cp -R docs/wiki/. "$work/wiki/"
if [ -z "$(git -C "$work/wiki" status --porcelain)" ]; then
  echo "The wiki already has these pages."
  exit 0
fi
[ "$head" = "$base" ] || fail "The wiki changed after this copy was taken (copy: $base, wiki now: $head). Refresh the copy and redo the edits."

while IFS= read -r -d '' page; do
  [ -f "docs/wiki/$page" ] || fail "docs/wiki no longer has $page; this job does not delete pages."
done < <(git -C "$work/wiki" ls-files -z)

git -C "$work/wiki" add -A
git -C "$work/wiki" \
  -c user.name="github-actions[bot]" \
  -c user.email="41898282+github-actions[bot]@users.noreply.github.com" \
  commit -q -m "docs: publish wiki edits from ${GITHUB_SHA:-a local run}"
git -C "$work/wiki" show --stat --format='Publishing %h' HEAD
# A plain push: it is rejected if someone edited the wiki in the meantime.
git -C "$work/wiki" push -q origin HEAD
