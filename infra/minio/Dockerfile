# Build the official RELEASE.2025-09-07T16-13-09Z sources by immutable revision.
FROM golang:1.25-bookworm AS build
ARG REV=07c3a429bfed433e49018cb0f78a52145d4bedeb
# 默认仍是 Go 官方 proxy，行为不变。MinIO 源码不带 vendor/，构建期必须联网取依赖，
# 在 proxy.golang.org 不可达的网络里用 --build-arg GOPROXY=https://goproxy.cn,direct 覆盖。
ARG GOPROXY=https://proxy.golang.org,direct
ENV GOPROXY=${GOPROXY}
WORKDIR /src
RUN curl -fsSL --retry 3 "https://codeload.github.com/minio/minio/tar.gz/$REV" | tar xz --strip-components=1
RUN CGO_ENABLED=0 go build -mod=readonly -trimpath -ldflags="-s -w" -o /bin/minio .

FROM debian:bookworm-slim
COPY --from=build /bin/minio /usr/bin/minio
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
ENTRYPOINT ["/usr/bin/minio"]
