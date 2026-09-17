#!/bin/sh
# split-dashboard-dist.sh strips the *other* Vite entry's HTML + entry-named
# JS chunk from a copy of dashboard/dist/. dashboard/vite.config.ts builds
# two SPA entries (index.html for the player dashboard, admin.html for the
# admin-only SPA) into one dist/ directory sharing a common runtime chunk;
# vault/web/ and vault/webadmin/ are two separate go:embed trees that must
# never cross-serve each other's SPA, so each tree starts from a full copy
# of dist/ and this script removes the entry that doesn't belong there.
#
# Called identically from the Dockerfile's vault-build stage and
# ci-vault.yml so the two never drift out of sync. See the Dockerfile's
# vault-build stage comment for the entry-naming assumption this relies on
# (Vite names each entry's own chunk after its rollupOptions.input key,
# e.g. "main-<hash>.js" / "admin-<hash>.js") and for the follow-up content-
# level check that catches it silently breaking.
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
    # index.html so vault's static handler serves it at "/".
    rm -f "$dir/index.html" "$dir"/assets/main-*.js
    mv "$dir/admin.html" "$dir/index.html"
    ;;
  *)
    echo "split-dashboard-dist.sh: unknown role '$role' (expected 'web' or 'webadmin')" >&2
    exit 1
    ;;
esac
