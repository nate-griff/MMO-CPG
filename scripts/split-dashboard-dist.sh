#!/bin/sh
# split-dashboard-dist.sh strips the *other* Vite entry's HTML + entry-named
# JS chunk from a copy of dashboard/dist/. dashboard/vite.config.ts builds
# two SPA entries (index.html for the player dashboard, admin.html for the
# admin-only SPA) into one dist/ directory sharing a common runtime chunk.
# The vault serves each from its own host and must never serve one app on the
# other's, so each folder starts as a full copy of dist/ and this script
# removes the entry that doesn't belong there.
#
# vault-worker/scripts/build-assets.sh calls it. It relies on Vite naming each
# entry's own chunk after its rollupOptions.input key ("main-<hash>.js",
# "admin-<hash>.js"). build-assets.sh then searches the files for admin code,
# to catch that changing.
#
# Usage: split-dashboard-dist.sh <web|webadmin> <dist-copy-dir>
set -eu

role="$1"
dir="$2"

case "$role" in
  web)
    # Player tree: drop the admin entry.
    rm -f "$dir/admin.html" "$dir"/assets/admin-*.js
    ;;
  webadmin)
    # Admin tree: drop the player entry, then promote admin.html to
    # index.html so the vault serves it at "/".
    rm -f "$dir/index.html" "$dir"/assets/main-*.js
    mv "$dir/admin.html" "$dir/index.html"
    ;;
  *)
    echo "split-dashboard-dist.sh: unknown role '$role' (expected 'web' or 'webadmin')" >&2
    exit 1
    ;;
esac
