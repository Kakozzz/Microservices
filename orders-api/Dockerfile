FROM golang:1.23-alpine AS builder

WORKDIR /build
COPY go.mod go.sum ./
COPY main.go .
RUN go mod tidy && CGO_ENABLED=0 GOOS=linux go build -ldflags="-s -w" -o /build/orders-api .

FROM alpine:3.20

RUN apk add --no-cache ca-certificates

ENV HOST=0.0.0.0 \
    PORT=8002 \
    DB_TYPE=sqlite \
    DB_PATH=/data/orders.db \
    DYNAMODB_TABLE=orders_table \
    AWS_REGION=us-east-1

WORKDIR /app
COPY --from=builder /build/orders-api /app/orders-api

RUN mkdir -p /data

EXPOSE 8002

CMD ["/app/orders-api"]
