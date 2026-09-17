FROM node:22-alpine@sha256:c610fcdfb1d5b4740dd70c284ed3cb16bb857e0f7166196e36a5501df7a3aa32 AS dashboard-build
WORKDIR /dashboard
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

FROM golang:1.25-alpine@sha256:1ae0735f00daffa3aaf1363a5184c0d2dc55c78e3db4ec70241cdac97bf84b59 AS vault-build
WORKDIR /vault
COPY vault/go.mod vault/go.sum ./
RUN go mod download
COPY vault/ ./
COPY scripts/split-dashboard-dist.sh ./scripts/split-dashboard-dist.sh
# `npm run build` (above) is one Vite build with two HTML entries
# (index.html for the player SPA, admin.html for the admin-only SPA -- see
# dashboard/vite.config.ts's build.rollupOptions.input), so both outputs
# land in the same dashboard/dist/ directory, sharing a common runtime
# chunk. web/ and webadmin/ are two separate go:embed trees (see
# vault/web/embed.go and vault/webadmin/embed.go) that must never cross-
# serve each other's SPA, so each copy below starts from the full dist/
# output and then runs scripts/split-dashboard-dist.sh (also called from
# ci-vault.yml, so the filter logic lives in one place) to remove the
# *other* entry's HTML + entry-specific JS chunk (Vite names each entry's
# own chunk after its rollupOptions.input key by default, e.g.
# "main-<hash>.js" / "admin-<hash>.js" -- this rule would need revisiting
# if either entry gains its own additional entry-named output file). The
# genuinely shared chunks (React runtime, index.css, favicon.svg) are
# harmless to duplicate in both trees -- they're framework/generic assets,
# not business logic specific to either surface.
COPY --from=dashboard-build /dashboard/dist/. ./web/
RUN sh ./scripts/split-dashboard-dist.sh web ./web
COPY --from=dashboard-build /dashboard/dist/. ./webadmin/
RUN sh ./scripts/split-dashboard-dist.sh webadmin ./webadmin
# The HTML-level checks above only prove the *entry points* are separated.
# They say nothing about the JS: the split relies on Vite naming each
# entry's own chunk after its rollupOptions.input key ("admin-<hash>.js"),
# which is genuine current Vite/Rollup behavior but not something anything
# here enforces -- a future Vite config change (e.g. a custom
# entryFileNames pattern with no entry-name prefix) would make
# `rm -f ./web/assets/admin-*.js` silently match nothing while every check
# above still passes, shipping the full admin bundle -- including its
# /admin/* API calls -- inside the player-facing image. Grep the actual JS
# content for a string that only the admin bundle's source ever contains
# (dashboard/src/adminApi.ts's literal "/admin/economy-config" fetch path)
# to catch that regression at the content level, not just the filename
# level.
RUN test -f ./web/index.html && test ! -e ./web/admin.html && \
    test -f ./webadmin/index.html && \
    grep -q 'MMO CPG Admin' ./webadmin/index.html && \
    ! grep -q 'MMO CPG Admin' ./web/index.html && \
    grep -rq 'admin/economy-config' ./webadmin/assets/ && \
    ! grep -rq 'admin/economy-config' ./web/assets/
RUN CGO_ENABLED=0 go build -o /vault-bin ./cmd/vault

FROM alpine:3.20@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc
RUN adduser -D -u 1000 vault
COPY --from=vault-build /vault-bin /usr/local/bin/vault
USER vault
WORKDIR /data
EXPOSE 8080
# EXPOSE is documentation only -- it doesn't publish the port itself (see
# docker-compose.yml, #71's separate scope, for actual port publishing).
# Listed here so the image's own metadata reflects that a second listener
# exists; whether it's ever reachable from outside localhost is entirely
# down to whether an operator sets ADMIN_BASE_URL, registers its OAuth
# redirect URI, and points a reverse proxy at it (see RELEASING.md).
EXPOSE 8081
ENTRYPOINT ["/usr/local/bin/vault"]
