#!/bin/sh
# Deploys the dev site: the vault and its admin address, both on workers.dev.
# Settings come from the environment, as in deploy.sh. CI runs it on every push
# to main. DRY_RUN=1 builds without uploading.
set -eu
cd "$(dirname "$0")/.."

required="WORKERS_SUBDOMAIN DISCORD_CLIENT_ID DISCORD_CLIENT_SECRET ADMIN_DISCORD_IDS VERSION"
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

# The account's workers.dev name, with or without the ".workers.dev".
subdomain=${WORKERS_SUBDOMAIN%.workers.dev}
case $subdomain in
  "" | *[!a-z0-9-]*)
    echo "WORKERS_SUBDOMAIN must be the name before .workers.dev, such as example" >&2
    exit 1
    ;;
esac
# The names in the two wrangler.devsite files.
player="mmo-cpg-vault-dev.$subdomain.workers.dev"
admin="mmo-cpg-vault-dev-admin.$subdomain.workers.dev"

umask 077
secrets=$(mktemp)
trap 'rm -f "$secrets"' EXIT
node -e '
  const { DISCORD_CLIENT_SECRET, ADMIN_DISCORD_IDS } = process.env;
  require("fs").writeFileSync(process.argv[1], JSON.stringify({ DISCORD_CLIENT_SECRET, ADMIN_DISCORD_IDS }));
' "$secrets"

npx wrangler deploy --config wrangler.devsite.jsonc ${DRY_RUN:+--dry-run} \
  --var "BASE_URL:https://$player" \
  --var "ADMIN_BASE_URL:https://$admin" \
  --var "DISCORD_CLIENT_ID:$DISCORD_CLIENT_ID" \
  --var "ADMIN_PLAYER_IDS:${ADMIN_PLAYER_IDS:-}" \
  --var "WEBAUTHN_RP_ID:${WEBAUTHN_RP_ID:-}" \
  --var "VERSION:$VERSION" \
  --secrets-file "$secrets"

# Second, because it binds to the Worker above.
npx wrangler deploy --config wrangler.devsite-admin.jsonc ${DRY_RUN:+--dry-run}

[ -z "${DRY_RUN:-}" ] || exit 0

# A new workers.dev address can take a few minutes to answer.
for _ in $(seq 30); do
  if curl -sf -D - -o /dev/null "https://$player/healthz" | tr -d '\r' | grep -qix "x-vault-version: $VERSION" &&
    curl -sf "https://$admin/" | grep -q 'MMO CPG Admin'; then
    echo "https://$player and https://$admin answer as $VERSION"
    exit 0
  fi
  sleep 10
done
echo "https://$player/healthz did not answer as $VERSION, or https://$admin did not serve the admin page" >&2
exit 1
