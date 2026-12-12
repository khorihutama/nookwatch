# syntax=docker/dockerfile:1

FROM node:22-alpine AS web-builder
WORKDIR /src/web
RUN corepack enable
COPY web/package.json web/pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY web/ ./
RUN pnpm run build

FROM golang:1.26-bookworm AS server-builder
ARG VERSION=dev
WORKDIR /src/server
COPY server/go.mod server/go.sum ./
RUN go mod download
COPY server/ ./
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath \
    -ldflags="-s -w -X main.version=${VERSION}" \
    -o /out/nookwatch ./cmd/nookwatch
RUN mkdir -p /out/data && chown 65532:65532 /out/data

FROM gcr.io/distroless/static-debian12:nonroot
WORKDIR /app
COPY --from=server-builder /out/nookwatch /nookwatch
COPY --from=server-builder --chown=65532:65532 /out/data /data
COPY --from=web-builder /src/web/dist /app/web

ENV NW_HTTP_ADDR=0.0.0.0:8080 \
    NW_DB_PATH=/data/nookwatch.db \
    NW_STATIC_DIR=/app/web \
    NW_TURN_PROVIDER=stun-only

EXPOSE 8080
VOLUME ["/data"]
USER nonroot:nonroot

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD ["/nookwatch", "--healthcheck"]

ENTRYPOINT ["/nookwatch"]
