const fs = require("node:fs");
const path = require("node:path");
const { DatabaseSync } = require("node:sqlite");
const { DynamoDBClient } = require("@aws-sdk/client-dynamodb");
const {
  DynamoDBDocumentClient,
  GetCommand,
  PutCommand,
  DeleteCommand,
  ScanCommand,
  UpdateCommand,
} = require("@aws-sdk/lib-dynamodb");
const express = require("express");

const HOST = process.env.HOST || "0.0.0.0";
const PORT = parseInt(process.env.PORT || "8003", 10);
const DB_TYPE = (process.env.DB_TYPE || "sqlite").trim().toLowerCase();
const DB_PATH = process.env.DB_PATH || "/data/products.db";
const DYNAMODB_TABLE = process.env.DYNAMODB_TABLE || "products_table";
const AWS_REGION =
  process.env.AWS_REGION || process.env.AWS_DEFAULT_REGION || "us-east-1";
const DYNAMODB_ENDPOINT = (process.env.DYNAMODB_ENDPOINT || "").trim();

const isDynamo = DB_TYPE === "dynamodb";

let db = null;
let docClient = null;

function nowUtc() {
  return new Date().toISOString().replace("T", " ").slice(0, 19);
}

if (isDynamo) {
  const clientConfig = { region: AWS_REGION };
  if (DYNAMODB_ENDPOINT) {
    clientConfig.endpoint = DYNAMODB_ENDPOINT;
    clientConfig.credentials = {
      accessKeyId: process.env.AWS_ACCESS_KEY_ID || "local",
      secretAccessKey: process.env.AWS_SECRET_ACCESS_KEY || "local",
    };
  }
  const baseClient = new DynamoDBClient(clientConfig);
  docClient = DynamoDBDocumentClient.from(baseClient);
} else {
  const dbDir = path.dirname(DB_PATH);
  if (dbDir && dbDir !== ".") {
    fs.mkdirSync(dbDir, { recursive: true });
  }
  db = new DatabaseSync(DB_PATH);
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
}

async function dynamoNextId() {
  const res = await docClient.send(
    new UpdateCommand({
      TableName: DYNAMODB_TABLE,
      Key: { id: "__counter__" },
      UpdateExpression: "ADD seq :inc",
      ExpressionAttributeValues: { ":inc": 1 },
      ReturnValues: "UPDATED_NEW",
    })
  );
  return Number(res.Attributes.seq);
}

function mapDynamoProduct(item) {
  return {
    id: Number(item.id),
    name: item.name,
    description: item.description || "",
    price: Number(item.price),
    stock: Number(item.stock),
    created_at: item.created_at || "",
  };
}

const asyncHandler = (fn) => (req, res, next) =>
  Promise.resolve(fn(req, res, next)).catch(next);

const app = express();
app.use((req, res, next) => {
  res.setHeader("Access-Control-Allow-Origin", "*");
  res.setHeader(
    "Access-Control-Allow-Methods",
    "GET, POST, PUT, PATCH, DELETE, OPTIONS"
  );
  res.setHeader("Access-Control-Allow-Headers", "Content-Type");
  if (req.method === "OPTIONS") {
    return res.sendStatus(204);
  }
  next();
});
app.use(express.json());

app.get("/health", (_req, res) => {
  const payload = {
    status: "ok",
    service: "products-api",
    db_type: DB_TYPE,
  };
  if (isDynamo) {
    payload.table = DYNAMODB_TABLE;
    payload.region = AWS_REGION;
  } else {
    payload.db_path = DB_PATH;
  }
  res.json(payload);
});

app.get(
  "/products",
  asyncHandler(async (_req, res) => {
    if (isDynamo) {
      const products = [];
      let exclusiveStartKey;
      do {
        const resp = await docClient.send(
          new ScanCommand({
            TableName: DYNAMODB_TABLE,
            ExclusiveStartKey: exclusiveStartKey,
          })
        );
        for (const item of resp.Items || []) {
          if (item.id === "__counter__") continue;
          products.push(mapDynamoProduct(item));
        }
        exclusiveStartKey = resp.LastEvaluatedKey;
      } while (exclusiveStartKey);

      products.sort((a, b) => a.id - b.id);
      return res.json({ products, count: products.length });
    }

    const rows = db
      .prepare(
        "SELECT id, name, description, price, stock, created_at FROM products ORDER BY id ASC"
      )
      .all();
    res.json({ products: rows, count: rows.length });
  })
);

app.get(
  "/products/:id",
  asyncHandler(async (req, res) => {
    const id = Number(req.params.id);
    if (!Number.isInteger(id) || id <= 0) {
      return res.status(400).json({ error: "Invalid product id" });
    }

    if (isDynamo) {
      const resp = await docClient.send(
        new GetCommand({
          TableName: DYNAMODB_TABLE,
          Key: { id: String(id) },
        })
      );
      if (!resp.Item) {
        return res.status(404).json({ error: "Product not found" });
      }
      return res.json(mapDynamoProduct(resp.Item));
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
  })
);

app.post(
  "/products",
  asyncHandler(async (req, res) => {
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

    const cleanName = name.trim();
    const cleanDesc = String(description).trim();

    if (isDynamo) {
      const newId = await dynamoNextId();
      const createdAt = nowUtc();
      const item = {
        id: String(newId),
        name: cleanName,
        description: cleanDesc,
        price,
        stock,
        created_at: createdAt,
      };
      await docClient.send(
        new PutCommand({
          TableName: DYNAMODB_TABLE,
          Item: item,
        })
      );
      return res.status(201).json(mapDynamoProduct(item));
    }

    const info = db
      .prepare(
        "INSERT INTO products (name, description, price, stock) VALUES (?, ?, ?, ?)"
      )
      .run(cleanName, cleanDesc, price, stock);

    const created = db
      .prepare(
        "SELECT id, name, description, price, stock, created_at FROM products WHERE id = ?"
      )
      .get(info.lastInsertRowid);

    res.status(201).json(created);
  })
);

app.put(
  "/products/:id",
  asyncHandler(async (req, res) => {
    const id = Number(req.params.id);
    if (!Number.isInteger(id) || id <= 0) {
      return res.status(400).json({ error: "Invalid product id" });
    }

    if (isDynamo) {
      const resp = await docClient.send(
        new GetCommand({
          TableName: DYNAMODB_TABLE,
          Key: { id: String(id) },
        })
      );
      const existing = resp.Item;
      if (!existing) {
        return res.status(404).json({ error: "Product not found" });
      }

      const { name, description, price, stock } = req.body || {};
      const newName = name !== undefined ? String(name).trim() : existing.name;
      const newDesc =
        description !== undefined
          ? String(description).trim()
          : existing.description || "";
      const newPrice = price !== undefined ? price : Number(existing.price);
      const newStock = stock !== undefined ? stock : Number(existing.stock);

      if (!newName) {
        return res.status(400).json({ error: "name cannot be empty" });
      }
      if (
        typeof newPrice !== "number" ||
        Number.isNaN(newPrice) ||
        newPrice < 0
      ) {
        return res.status(400).json({ error: "price must be a number >= 0" });
      }
      if (!Number.isInteger(newStock) || newStock < 0) {
        return res
          .status(400)
          .json({ error: "stock must be an integer >= 0" });
      }

      const updatedItem = {
        id: String(id),
        name: newName,
        description: newDesc,
        price: newPrice,
        stock: newStock,
        created_at: existing.created_at || nowUtc(),
      };
      await docClient.send(
        new PutCommand({
          TableName: DYNAMODB_TABLE,
          Item: updatedItem,
        })
      );
      return res.json(mapDynamoProduct(updatedItem));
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
      description !== undefined
        ? String(description).trim()
        : existing.description;
    const newPrice = price !== undefined ? price : existing.price;
    const newStock = stock !== undefined ? stock : existing.stock;

    if (!newName) {
      return res.status(400).json({ error: "name cannot be empty" });
    }
    if (
      typeof newPrice !== "number" ||
      Number.isNaN(newPrice) ||
      newPrice < 0
    ) {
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
  })
);

app.delete(
  "/products/:id",
  asyncHandler(async (req, res) => {
    const id = Number(req.params.id);
    if (!Number.isInteger(id) || id <= 0) {
      return res.status(400).json({ error: "Invalid product id" });
    }

    if (isDynamo) {
      const resp = await docClient.send(
        new DeleteCommand({
          TableName: DYNAMODB_TABLE,
          Key: { id: String(id) },
          ReturnValues: "ALL_OLD",
        })
      );
      if (!resp.Attributes) {
        return res.status(404).json({ error: "Product not found" });
      }
      return res.json({ deleted: true, id });
    }

    const info = db.prepare("DELETE FROM products WHERE id = ?").run(id);
    if (info.changes === 0) {
      return res.status(404).json({ error: "Product not found" });
    }
    res.json({ deleted: true, id });
  })
);

app.use((err, _req, res, _next) => {
  if (err && err.type === "entity.parse.failed") {
    return res.status(400).json({ error: "Invalid JSON payload" });
  }
  console.error(err);
  res.status(500).json({ error: err.message || "Internal server error" });
});

app.listen(PORT, HOST, () => {
  const target = isDynamo ? `dynamodb:${DYNAMODB_TABLE}` : DB_PATH;
  console.log(`products-api listening on http://${HOST}:${PORT} (${target})`);
});
