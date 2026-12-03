package com.microservices.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

public class AuthApp {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private static String dbType;
    private static String dbPath;
    private static String jdbcUrl;
    private static String dynamoTable;
    private static String awsRegion;
    private static String dynamoEndpoint;
    private static DynamoDbClient dynamoClient;

    public static void main(String[] args) throws Exception {
        String host = env("HOST", "0.0.0.0");
        int port = Integer.parseInt(env("PORT", "8001"));
        dbType = env("DB_TYPE", "sqlite").toLowerCase();
        dbPath = env("DB_PATH", "/data/auth.db");
        jdbcUrl = "jdbc:sqlite:" + dbPath;
        dynamoTable = env("DYNAMODB_TABLE", "auth_table");
        awsRegion = env("AWS_REGION", env("AWS_DEFAULT_REGION", "us-east-1"));
        dynamoEndpoint = env("DYNAMODB_ENDPOINT", "");

        String seedUser = env("SEED_USER", "mc");
        String seedPassword = env("SEED_PASSWORD", "admin123");

        initDb(seedUser, seedPassword);

        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/health", AuthApp::handleHealth);
        server.createContext("/auth/status", AuthApp::handleStatus);
        server.createContext("/auth/login", AuthApp::handleLogin);
        server.createContext("/auth/logs", AuthApp::handleLogs);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();

        String target = isDynamo() ? "dynamodb:" + dynamoTable : dbPath;
        System.out.printf("auth-api listening on http://%s:%d (%s)%n", host, port, target);
    }

    private static boolean isDynamo() {
        return "dynamodb".equals(dbType);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String nowUtc() {
        return TS_FMT.format(Instant.now());
    }

    private static void initDb(String seedUser, String seedPassword) throws SQLException {
        if (isDynamo()) {
            DynamoDbClientBuilder builder = DynamoDbClient.builder()
                    .httpClient(UrlConnectionHttpClient.create())
                    .region(Region.of(awsRegion));
            if (!dynamoEndpoint.isBlank()) {
                builder.endpointOverride(URI.create(dynamoEndpoint));
                String accessKey = env("AWS_ACCESS_KEY_ID", "local");
                String secretKey = env("AWS_SECRET_ACCESS_KEY", "local");
                builder.credentialsProvider(
                        StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
            } else {
                builder.credentialsProvider(DefaultCredentialsProvider.create());
            }
            dynamoClient = builder.build();

            Map<String, AttributeValue> userItem = new HashMap<>();
            userItem.put("id", AttributeValue.fromS("USER#" + seedUser));
            userItem.put("record_type", AttributeValue.fromS("user"));
            userItem.put("username", AttributeValue.fromS(seedUser));
            userItem.put("password_hash", AttributeValue.fromS(sha256(seedPassword)));
            userItem.put("role", AttributeValue.fromS("admin"));
            userItem.put("created_at", AttributeValue.fromS(nowUtc()));

            try {
                dynamoClient.putItem(PutItemRequest.builder()
                        .tableName(dynamoTable)
                        .item(userItem)
                        .conditionExpression("attribute_not_exists(id)")
                        .build());
            } catch (ConditionalCheckFailedException ignored) {
                // Seed user already exists in DynamoDB
            }
            return;
        }

        File dbFile = new File(dbPath);
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL;");
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS auth_users (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'admin',
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
            """);
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS login_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL,
                    success INTEGER NOT NULL,
                    message TEXT NOT NULL,
                    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
            """);

            String hash = sha256(seedPassword);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO auth_users (username, password_hash, role) VALUES (?, ?, 'admin')")) {
                ps.setString(1, seedUser);
                ps.setString(2, hash);
                ps.executeUpdate();
            }
        }
    }

    private static int dynamoNextLogId() {
        UpdateItemResponse resp = dynamoClient.updateItem(UpdateItemRequest.builder()
                .tableName(dynamoTable)
                .key(Map.of("id", AttributeValue.fromS("__counter__")))
                .updateExpression("ADD seq :inc")
                .expressionAttributeValues(Map.of(":inc", AttributeValue.fromN("1")))
                .returnValues(ReturnValue.UPDATED_NEW)
                .build());
        return Integer.parseInt(resp.attributes().get("seq").n());
    }

    private static List<Map<String, AttributeValue>> dynamoScanAll() {
        List<Map<String, AttributeValue>> all = new ArrayList<>();
        Map<String, AttributeValue> lastKey = null;
        do {
            ScanRequest.Builder req = ScanRequest.builder().tableName(dynamoTable);
            if (lastKey != null && !lastKey.isEmpty()) {
                req.exclusiveStartKey(lastKey);
            }
            ScanResponse resp = dynamoClient.scan(req.build());
            all.addAll(resp.items());
            lastKey = resp.lastEvaluatedKey();
        } while (lastKey != null && !lastKey.isEmpty());
        return all;
    }

    private static void handleHealth(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("service", "auth-api");
        body.put("db_type", dbType);
        if (isDynamo()) {
            body.put("table", dynamoTable);
            body.put("region", awsRegion);
        } else {
            body.put("db_path", dbPath);
        }
        sendJson(exchange, 200, body);
    }

    private static void handleStatus(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }

        if (isDynamo()) {
            try {
                int totalUsers = 0;
                int totalAttempts = 0;
                for (Map<String, AttributeValue> item : dynamoScanAll()) {
                    AttributeValue rt = item.get("record_type");
                    if (rt == null) continue;
                    if ("user".equals(rt.s())) totalUsers++;
                    else if ("log".equals(rt.s())) totalAttempts++;
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("status", "ok");
                body.put("service", "auth-api");
                body.put("db_type", dbType);
                body.put("total_users", totalUsers);
                body.put("total_login_attempts", totalAttempts);
                sendJson(exchange, 200, body);
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("error", "DynamoDB error", "details", e.getMessage()));
            }
            return;
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             Statement stmt = conn.createStatement()) {
            int totalUsers = 0;
            int totalAttempts = 0;
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM auth_users")) {
                if (rs.next()) totalUsers = rs.getInt(1);
            }
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM login_logs")) {
                if (rs.next()) totalAttempts = rs.getInt(1);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ok");
            body.put("service", "auth-api");
            body.put("db_type", dbType);
            body.put("total_users", totalUsers);
            body.put("total_login_attempts", totalAttempts);
            sendJson(exchange, 200, body);
        } catch (SQLException e) {
            sendJson(exchange, 500, Map.of("error", "Database error", "details", e.getMessage()));
        }
    }

    private static void handleLogin(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }

        Map<String, String> payload;
        try {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            payload = MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            sendJson(exchange, 400, Map.of("authenticated", false, "message", "Invalid JSON payload"));
            return;
        }

        String username = payload.getOrDefault("username", "").trim();
        String password = payload.getOrDefault("password", "");

        if (username.isEmpty() || password.isEmpty()) {
            sendJson(exchange, 400, Map.of("authenticated", false, "message", "username and password are required"));
            return;
        }

        if (isDynamo()) {
            try {
                Map<String, AttributeValue> userItem = dynamoClient.getItem(GetItemRequest.builder()
                        .tableName(dynamoTable)
                        .key(Map.of("id", AttributeValue.fromS("USER#" + username)))
                        .build()).item();

                String storedHash = (userItem != null && userItem.containsKey("password_hash"))
                        ? userItem.get("password_hash").s()
                        : null;
                String role = (userItem != null && userItem.containsKey("role"))
                        ? userItem.get("role").s()
                        : null;

                boolean valid = storedHash != null && storedHash.equals(sha256(password));
                String message = valid ? "Login successful" : "Invalid credentials";

                int logId = dynamoNextLogId();
                Map<String, AttributeValue> logItem = new HashMap<>();
                logItem.put("id", AttributeValue.fromS("LOG#" + logId));
                logItem.put("record_type", AttributeValue.fromS("log"));
                logItem.put("log_id", AttributeValue.fromN(String.valueOf(logId)));
                logItem.put("username", AttributeValue.fromS(username));
                logItem.put("success", AttributeValue.fromN(valid ? "1" : "0"));
                logItem.put("message", AttributeValue.fromS(message));
                logItem.put("created_at", AttributeValue.fromS(nowUtc()));
                dynamoClient.putItem(PutItemRequest.builder().tableName(dynamoTable).item(logItem).build());

                Map<String, Object> body = new LinkedHashMap<>();
                body.put("authenticated", valid);
                body.put("username", username);
                if (valid && role != null) {
                    body.put("role", role);
                }
                body.put("message", message);
                sendJson(exchange, valid ? 200 : 401, body);
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("error", "DynamoDB error", "details", e.getMessage()));
            }
            return;
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
            String storedHash = null;
            String role = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT password_hash, role FROM auth_users WHERE username = ?")) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        storedHash = rs.getString("password_hash");
                        role = rs.getString("role");
                    }
                }
            }

            boolean valid = storedHash != null && storedHash.equals(sha256(password));
            String message = valid ? "Login successful" : "Invalid credentials";

            try (PreparedStatement logPs = conn.prepareStatement(
                    "INSERT INTO login_logs (username, success, message) VALUES (?, ?, ?)")) {
                logPs.setString(1, username);
                logPs.setInt(2, valid ? 1 : 0);
                logPs.setString(3, message);
                logPs.executeUpdate();
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("authenticated", valid);
            body.put("username", username);
            if (valid) {
                body.put("role", role);
            }
            body.put("message", message);
            sendJson(exchange, valid ? 200 : 401, body);
        } catch (SQLException e) {
            sendJson(exchange, 500, Map.of("error", "Database error", "details", e.getMessage()));
        }
    }

    private static void handleLogs(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }

        if (isDynamo()) {
            try {
                List<Map<String, Object>> logs = new ArrayList<>();
                for (Map<String, AttributeValue> item : dynamoScanAll()) {
                    AttributeValue rt = item.get("record_type");
                    if (rt == null || !"log".equals(rt.s())) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", Integer.parseInt(item.get("log_id").n()));
                    row.put("username", item.get("username").s());
                    row.put("success", "1".equals(item.get("success").n()));
                    row.put("message", item.get("message").s());
                    row.put("created_at", item.get("created_at").s());
                    logs.add(row);
                }
                logs.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("id")).reversed());
                if (logs.size() > 50) {
                    logs = logs.subList(0, 50);
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("logs", logs);
                body.put("count", logs.size());
                sendJson(exchange, 200, body);
            } catch (Exception e) {
                sendJson(exchange, 500, Map.of("error", "DynamoDB error", "details", e.getMessage()));
            }
            return;
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id, username, success, message, created_at FROM login_logs ORDER BY id DESC LIMIT 50");
             ResultSet rs = ps.executeQuery()) {
            List<Map<String, Object>> logs = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getInt("id"));
                row.put("username", rs.getString("username"));
                row.put("success", rs.getInt("success") == 1);
                row.put("message", rs.getString("message"));
                row.put("created_at", rs.getString("created_at"));
                logs.add(row);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("logs", logs);
            body.put("count", logs.size());
            sendJson(exchange, 200, body);
        } catch (SQLException e) {
            sendJson(exchange, 500, Map.of("error", "Database error", "details", e.getMessage()));
        }
    }

    private static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encoded = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(encoded);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static boolean handleCorsPreflight(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            addCorsHeaders(exchange);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    private static void sendJson(HttpExchange exchange, int statusCode, Object data) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(data);
        addCorsHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
