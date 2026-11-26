const fs = require("node:fs");
const path = require("node:path");
const { DatabaseSync } = require("node:sqlite");
const express = require("express");

const HOST = process.env.HOST || "0.0.0.0";
const PORT = parseInt(process.env.PORT || "8003", 10);
const DB_PATH = process.env.DB_PATH || "/data/products.db";

const dbDir = path.dirname(DB_PATH);
if (dbDir && dbDir !== ".") {
  fs.mkdirSync(dbDir, { recursive: true });
}

const db = new DatabaseSync(DB_PATH);
db.exec("PRAGMA journal_mode=WAL;");
db.exec(`
  CREATE TABLE IF NOT EXISTS products (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    price REAL NOT NULL,
    stock INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
  )
`);

const app = express();
app.use((req, res, next) => {
  res.setHeader("Access-Control-Allow-Origin", "*");
  res.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
  res.setHeader("Access-Control-Allow-Headers", "Content-Type");
  if (req.method === "OPTIONS") {
    return res.sendStatus(204);
  }
  next();
});
app.use(express.json());

app.get("/health", (_req, res) => {
  res.json({ status: "ok", service: "products-api", db_path: DB_PATH });
});

app.get("/products", (_req, res) => {
  const rows = db
    .prepare(
      "SELECT id, name, description, price, stock, created_at FROM products ORDER BY id ASC"
    )
    .all();
  res.json({ products: rows, count: rows.length });
});

app.get("/products/:id", (req, res) => {
  const id = Number(req.params.id);
  if (!Number.isInteger(id) || id <= 0) {
    return res.status(400).json({ error: "Invalid product id" });
  }
  const row = db
    .prepare(
      "SELECT id, name, description, price, stock, created_at FROM products WHERE id = ?"
    )
    .get(id);
  if (!row) {
    return res.status(404).json({ error: "Product not found" });
  }
  res.json(row);
});

app.post("/products", (req, res) => {
  const { name, description = "", price, stock = 0 } = req.body || {};

  if (typeof name !== "string" || name.trim().length === 0) {
    return res.status(400).json({ error: "name is required" });
  }
  if (typeof price !== "number" || Number.isNaN(price) || price < 0) {
    return res.status(400).json({ error: "price must be a number >= 0" });
  }
  if (!Number.isInteger(stock) || stock < 0) {
    return res.status(400).json({ error: "stock must be an integer >= 0" });
  }

  const info = db
    .prepare(
      "INSERT INTO products (name, description, price, stock) VALUES (?, ?, ?, ?)"
    )
    .run(name.trim(), String(description).trim(), price, stock);

  const created = db
    .prepare(
      "SELECT id, name, description, price, stock, created_at FROM products WHERE id = ?"
    )
    .get(info.lastInsertRowid);

  res.status(201).json(created);
});

app.put("/products/:id", (req, res) => {
  const id = Number(req.params.id);
  if (!Number.isInteger(id) || id <= 0) {
    return res.status(400).json({ error: "Invalid product id" });
  }

  const existing = db
    .prepare(
      "SELECT id, name, description, price, stock, created_at FROM products WHERE id = ?"
    )
    .get(id);
  if (!existing) {
    return res.status(404).json({ error: "Product not found" });
  }

  const { name, description, price, stock } = req.body || {};
  const newName = name !== undefined ? String(name).trim() : existing.name;
  const newDesc =
    description !== undefined ? String(description).trim() : existing.description;
  const newPrice = price !== undefined ? price : existing.price;
  const newStock = stock !== undefined ? stock : existing.stock;

  if (!newName) {
    return res.status(400).json({ error: "name cannot be empty" });
  }
  if (typeof newPrice !== "number" || Number.isNaN(newPrice) || newPrice < 0) {
    return res.status(400).json({ error: "price must be a number >= 0" });
  }
  if (!Number.isInteger(newStock) || newStock < 0) {
    return res.status(400).json({ error: "stock must be an integer >= 0" });
  }

  db.prepare(
    "UPDATE products SET name = ?, description = ?, price = ?, stock = ? WHERE id = ?"
  ).run(newName, newDesc, newPrice, newStock, id);

  const updated = db
    .prepare(
      "SELECT id, name, description, price, stock, created_at FROM products WHERE id = ?"
    )
    .get(id);
  res.json(updated);
});

app.delete("/products/:id", (req, res) => {
  const id = Number(req.params.id);
  if (!Number.isInteger(id) || id <= 0) {
    return res.status(400).json({ error: "Invalid product id" });
  }
  const info = db.prepare("DELETE FROM products WHERE id = ?").run(id);
  if (info.changes === 0) {
    return res.status(404).json({ error: "Product not found" });
  }
  res.json({ deleted: true, id });
});

app.use((err, _req, res, _next) => {
  if (err && err.type === "entity.parse.failed") {
    return res.status(400).json({ error: "Invalid JSON payload" });
  }
  res.status(500).json({ error: "Internal server error" });
});

app.listen(PORT, HOST, () => {
  console.log(`products-api listening on http://${HOST}:${PORT} (db: ${DB_PATH})`);
});
