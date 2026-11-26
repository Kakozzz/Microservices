package com.microservices.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

public class AuthApp {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static String dbPath;
    private static String jdbcUrl;

    public static void main(String[] args) throws Exception {
        String host = env("HOST", "0.0.0.0");
        int port = Integer.parseInt(env("PORT", "8001"));
        dbPath = env("DB_PATH", "/data/auth.db");
        jdbcUrl = "jdbc:sqlite:" + dbPath;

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

        System.out.printf("auth-api listening on http://%s:%d (db: %s)%n", host, port, dbPath);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static void initDb(String seedUser, String seedPassword) throws SQLException {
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

    private static void handleHealth(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("service", "auth-api");
        body.put("db_path", dbPath);
        sendJson(exchange, 200, body);
    }

    private static void handleStatus(HttpExchange exchange) throws IOException {
        if (handleCorsPreflight(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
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
