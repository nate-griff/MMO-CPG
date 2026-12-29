#!/usr/bin/env bash
# Builds the Stardew mod's release zip and checks what is in it.
#
# usage: package.sh <game-folder> <out-folder> [version]
#
# <game-folder> is the game, or the StardewModders reference assemblies. With a
# version, the zip and the manifest inside it carry that version; without one,
# Mod/manifest.json's own. The manifest on disk is put back afterwards.
set -euo pipefail

game=$(cd "$1" && pwd)
mkdir -p "$2"
out=$(cd "$2" && pwd)
cd "$(dirname "$0")"

work=$(mktemp -d)
cp Mod/manifest.json "$work/manifest.json"
trap 'cp "$work/manifest.json" Mod/manifest.json; rm -rf "${work:?}"' EXIT

version=${3:-$(jq -r .Version Mod/manifest.json)}
jq --arg version "$version" '.Version = $version' "$work/manifest.json" > Mod/manifest.json

dotnet build Mod -c Release -p:GamePath="$game" -p:EnableModDeploy=false \
  -p:EnableModZip=true -p:ModFolderName=MmoCpg -p:ModZipPath="$work/zip"

zip="$out/mmo-cpg-stardew-$version.zip"
mv "$work"/zip/*.zip "$zip"

# Only this project's own files may ship, never the game's or SMAPI's.
entries=$(unzip -Z1 "$zip" | grep -v '/$')
echo "$entries"
for needed in manifest.json LICENSE MmoCpg.Stardew.dll MmoCpg.Stardew.Core.dll; do
  grep -qxF "MmoCpg/$needed" <<<"$entries" || { echo "::error::MmoCpg/$needed is missing from the zip"; exit 1; }
done
extra=$(grep -vE '^MmoCpg/(manifest\.json|LICENSE|MmoCpg\.Stardew[^/]*)$' <<<"$entries" || true)
[ -z "$extra" ] || { echo "::error::unexpected files in the zip: $extra"; exit 1; }
echo "Built $zip"
