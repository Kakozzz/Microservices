FROM node:22-alpine AS builder

WORKDIR /build
COPY package.json ./
RUN npm install --omit=dev

FROM node:22-alpine

ENV NODE_ENV=production \
    HOST=0.0.0.0 \
    PORT=8003 \
    DB_PATH=/data/products.db

WORKDIR /app
COPY --from=builder /build/node_modules ./node_modules
COPY package.json server.js ./

RUN mkdir -p /data

EXPOSE 8003

CMD ["node", "server.js"]
