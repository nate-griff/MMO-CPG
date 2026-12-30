# The vault for hosting without Cloudflare. Build from the repository root:
#   docker build -f vault-worker/selfhost/Dockerfile -t mmo-cpg-vault .
FROM node:22-bookworm-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS build
WORKDIR /src/vault-worker
ENV CI=true WRANGLER_SEND_METRICS=false
COPY vault-worker/package.json vault-worker/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY dashboard/ ../dashboard/
COPY scripts/split-dashboard-dist.sh ../scripts/
COPY vault-worker/ ./
# The same dashboard build and bundler that a Cloudflare deploy uses. workerd is
# the runtime at the version package-lock.json pins.
RUN npm run assets \
  && npx wrangler deploy selfhost/entry.ts --dry-run --outdir /tmp/bundle \
  && mkdir -p /out/app /out/data \
  && cp /tmp/bundle/entry.js selfhost/config.capnp /out/app/ \
  && cp -r public /out/app/public \
  && cp "$(node -p "require('workerd').default")" /out/workerd

# No shell or package manager: glibc, CA certificates and the runtime.
FROM gcr.io/distroless/cc-debian12:nonroot@sha256:9dac0a79194e45a7da0158a9c6da57b217585af0786db3845d1f0ec1a0dd182f
COPY --from=build /out/workerd /usr/local/bin/workerd
COPY --from=build /out/app /app
# A new named volume takes this owner.
COPY --from=build --chown=65532:65532 /out/data /data
# What /healthz reports in X-Vault-Version.
ARG VERSION=selfhost
ENV VERSION=$VERSION
VOLUME /data
EXPOSE 8080
CMD ["/usr/local/bin/workerd", "serve", "/app/config.capnp"]
