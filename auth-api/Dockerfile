FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder

WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B clean package -DskipTests

FROM eclipse-temurin:21-jre-alpine

ENV HOST=0.0.0.0 \
    PORT=8001 \
    DB_TYPE=sqlite \
    DB_PATH=/data/auth.db \
    DYNAMODB_TABLE=auth_table \
    AWS_REGION=us-east-1 \
    SEED_USER=mc \
    SEED_PASSWORD=admin123 \
    JAVA_TOOL_OPTIONS="-Xms64m -Xmx192m -XX:+UseSerialGC"

WORKDIR /app
COPY --from=builder /build/target/auth-api.jar /app/auth-api.jar

RUN mkdir -p /data

EXPOSE 8001

CMD ["java", "-jar", "/app/auth-api.jar"]
