FROM node:22-alpine AS dashboard-build
WORKDIR /dashboard
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

FROM golang:1.25-alpine AS vault-build
WORKDIR /vault
COPY vault/go.mod vault/go.sum ./
RUN go mod download
COPY vault/ ./
COPY --from=dashboard-build /dashboard/dist/. ./web/
RUN CGO_ENABLED=0 go build -o /vault-bin ./cmd/vault

FROM alpine:3.20
RUN adduser -D -u 1000 vault
COPY --from=vault-build /vault-bin /usr/local/bin/vault
USER vault
WORKDIR /data
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/vault"]
