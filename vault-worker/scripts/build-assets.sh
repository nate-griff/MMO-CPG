#!/bin/sh
# Builds the two dashboard apps into public/player and public/admin, and fails
# if admin code reaches the player bundle.
set -eu
cd "$(dirname "$0")/.."
(cd ../dashboard && npm ci && npm run build)
rm -rf public
mkdir -p public/player public/admin
cp -r ../dashboard/dist/. public/player/
sh ../scripts/split-dashboard-dist.sh web public/player
cp -r ../dashboard/dist/. public/admin/
sh ../scripts/split-dashboard-dist.sh webadmin public/admin
test -f public/player/index.html
test ! -e public/player/admin.html
test -f public/admin/index.html
grep -q 'MMO CPG Admin' public/admin/index.html
! grep -q 'MMO CPG Admin' public/player/index.html
grep -rq 'admin/economy-config' public/admin/assets/
! grep -rq 'admin/economy-config' public/player/assets/
