// The dev site's second host name (wrangler.devsite-admin.jsonc). The request
// keeps its URL, so the vault sees which host was asked for.
export default {
  fetch(request: Request, env: { VAULT_SITE: Fetcher }): Promise<Response> {
    return env.VAULT_SITE.fetch(request);
  },
} satisfies ExportedHandler<{ VAULT_SITE: Fetcher }>;
