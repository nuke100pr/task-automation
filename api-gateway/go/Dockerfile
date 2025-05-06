# syntax=docker/dockerfile:1
# Build context: the repository root (the image also carries the static dashboard).
FROM golang:1.22-alpine AS build
WORKDIR /src
COPY api-gateway/go/go.mod ./
COPY api-gateway/go/ ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/gateway ./cmd/gateway

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/gateway /gateway
COPY frontend/ /web/
ENV FRONTEND_DIR=/web LISTEN_ADDR=:8000
EXPOSE 8000
ENTRYPOINT ["/gateway"]
