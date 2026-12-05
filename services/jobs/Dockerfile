# Build context: services/jobs. Static binary (no cgo); the SQL migrations are embedded in it.
# Pinned tags were checked on the registries on 2026-11-25. No secret enters an ARG, ENV or layer.
FROM golang:1.27.4-alpine3.23 AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/jobs ./cmd/jobs

FROM alpine:3.23.4
WORKDIR /app
COPY --from=build /out/jobs /app/jobs
USER 10001:10001
EXPOSE 8083
CMD ["/app/jobs"]
