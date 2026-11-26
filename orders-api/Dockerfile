FROM golang:1.23-alpine AS builder

WORKDIR /build
COPY go.mod go.sum ./
RUN go mod download
COPY main.go .
RUN CGO_ENABLED=0 GOOS=linux go build -ldflags="-s -w" -o /build/orders-api .

FROM alpine:3.20

ENV HOST=0.0.0.0 \
    PORT=8002 \
    DB_PATH=/data/orders.db

WORKDIR /app
COPY --from=builder /build/orders-api /app/orders-api

RUN mkdir -p /data

EXPOSE 8002

CMD ["/app/orders-api"]
