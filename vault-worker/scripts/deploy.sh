#!/bin/sh
# Deploys the vault, taking every setting from the environment, so that a fork
# needs no code change. Release CI runs it. DRY_RUN=1 builds without uploading.
set -eu
cd "$(dirname "$0")/.."

required="BASE_URL ADMIN_BASE_URL DISCORD_CLIENT_ID DISCORD_CLIENT_SECRET ADMIN_DISCORD_IDS VERSION"
[ -n "${DRY_RUN:-}" ] || required="$required CLOUDFLARE_API_TOKEN CLOUDFLARE_ACCOUNT_ID"
missing=""
for name in $required; do
  eval "value=\${$name:-}"
  [ -n "$value" ] || missing="$missing $name"
done
if [ -n "$missing" ]; then
  echo "missing settings:$missing" >&2
  exit 1
fi

# The custom domains come from the two addresses, each https://host and no more.
host() {
  node -e '
    const [name, value] = process.argv.slice(1);
    let url;
    try { url = new URL(value); } catch {}
    if (!url || url.protocol !== "https:" || url.port || value.replace(/\/$/, "") !== url.origin) {
      console.error(`${name} must look like https://vault.example.com`);
      process.exit(1);
    }
    console.log(url.hostname);
  ' "$1" "$2"
}
player=$(host BASE_URL "$BASE_URL")
admin=$(host ADMIN_BASE_URL "$ADMIN_BASE_URL")
if [ "$player" = "$admin" ]; then
  echo "BASE_URL and ADMIN_BASE_URL must use different host names" >&2
  exit 1
fi

umask 077
secrets=$(mktemp)
trap 'rm -f "$secrets"' EXIT
node -e '
  const { DISCORD_CLIENT_SECRET, ADMIN_DISCORD_IDS } = process.env;
  require("fs").writeFileSync(process.argv[1], JSON.stringify({ DISCORD_CLIENT_SECRET, ADMIN_DISCORD_IDS }));
' "$secrets"

npx wrangler deploy ${DRY_RUN:+--dry-run} \
  --var "BASE_URL:https://$player" \
  --var "ADMIN_BASE_URL:https://$admin" \
  --var "DISCORD_CLIENT_ID:$DISCORD_CLIENT_ID" \
  --var "ADMIN_PLAYER_IDS:${ADMIN_PLAYER_IDS:-}" \
  --var "WEBAUTHN_RP_ID:${WEBAUTHN_RP_ID:-}" \
  --var "VERSION:$VERSION" \
  --domain "$player" --domain "$admin" \
  --secrets-file "$secrets"

[ -z "${DRY_RUN:-}" ] || exit 0

# A new custom domain takes a few minutes to get its certificate.
for _ in $(seq 30); do
  # healthz takes GET only.
  if curl -sf -D - -o /dev/null "https://$player/healthz" | tr -d '\r' | grep -qix "x-vault-version: $VERSION"; then
    echo "https://$player answers as $VERSION"
    exit 0
  fi
  sleep 10
done
echo "https://$player/healthz did not answer as $VERSION" >&2
exit 1
