# Build context: services/search. Static binary (no cgo); the SQL migrations are embedded in it.
# Pinned tags are the ones of services/jobs/Dockerfile. No secret enters an ARG, ENV or layer.
FROM golang:1.27.4-alpine3.23 AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/search ./cmd/search

FROM alpine:3.23.4
WORKDIR /app
COPY --from=build /out/search /app/search
USER 10001:10001
EXPOSE 8085
CMD ["/app/search"]
