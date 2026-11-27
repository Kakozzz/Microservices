import hashlib
import os
import sqlite3
from contextlib import contextmanager
from typing import Optional

from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

DB_PATH = os.getenv("DB_PATH", "/data/users.db")
HOST = os.getenv("HOST", "0.0.0.0")
PORT = int(os.getenv("PORT", "8000"))

app = FastAPI(title="Users API", version="1.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


def hash_password(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def init_db() -> None:
    db_dir = os.path.dirname(DB_PATH)
    if db_dir:
        os.makedirs(db_dir, exist_ok=True)
    with sqlite3.connect(DB_PATH) as conn:
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                email TEXT NOT NULL UNIQUE,
                password TEXT NOT NULL DEFAULT '',
                role TEXT NOT NULL DEFAULT 'user',
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """
        )
        cols = [row[1] for row in conn.execute("PRAGMA table_info(users)").fetchall()]
        if "password" not in cols:
            conn.execute("ALTER TABLE users ADD COLUMN password TEXT NOT NULL DEFAULT ''")
        conn.commit()


@contextmanager
def get_db():
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    try:
        yield conn
    finally:
        conn.close()


class UserCreate(BaseModel):
    name: str = Field(..., min_length=1, max_length=120)
    email: str = Field(..., min_length=3, max_length=255)
    password: str = Field(default="123456", min_length=1, max_length=255)
    role: str = Field(default="user", min_length=1, max_length=50)


class UserUpdate(BaseModel):
    name: Optional[str] = Field(default=None, min_length=1, max_length=120)
    email: Optional[str] = Field(default=None, min_length=3, max_length=255)
    password: Optional[str] = Field(default=None, min_length=1, max_length=255)
    role: Optional[str] = Field(default=None, min_length=1, max_length=50)


@app.on_event("startup")
def on_startup() -> None:
    init_db()


@app.get("/health")
def health():
    return {"status": "ok", "service": "users-api", "db_path": DB_PATH}


@app.get("/users")
def list_users():
    with get_db() as conn:
        rows = conn.execute(
            "SELECT id, name, email, role, created_at FROM users ORDER BY id ASC"
        ).fetchall()
        return {"users": [dict(r) for r in rows], "count": len(rows)}


@app.get("/users/{user_id}")
def get_user(user_id: int):
    with get_db() as conn:
        row = conn.execute(
            "SELECT id, name, email, role, created_at FROM users WHERE id = ?",
            (user_id,),
        ).fetchone()
        if not row:
            raise HTTPException(status_code=404, detail="User not found")
        return dict(row)


@app.post("/users", status_code=201)
def create_user(payload: UserCreate):
    with get_db() as conn:
        try:
            cursor = conn.execute(
                "INSERT INTO users (name, email, password, role) VALUES (?, ?, ?, ?)",
                (
                    payload.name.strip(),
                    payload.email.strip().lower(),
                    hash_password(payload.password),
                    payload.role.strip(),
                ),
            )
            conn.commit()
            user_id = cursor.lastrowid
        except sqlite3.IntegrityError:
            raise HTTPException(status_code=409, detail="Email already exists")

        row = conn.execute(
            "SELECT id, name, email, role, created_at FROM users WHERE id = ?",
            (user_id,),
        ).fetchone()
        return dict(row)


@app.put("/users/{user_id}")
def update_user(user_id: int, payload: UserUpdate):
    with get_db() as conn:
        existing = conn.execute(
            "SELECT id, name, email, password, role, created_at FROM users WHERE id = ?",
            (user_id,),
        ).fetchone()
        if not existing:
            raise HTTPException(status_code=404, detail="User not found")

        new_name = payload.name.strip() if payload.name is not None else existing["name"]
        new_email = (
            payload.email.strip().lower()
            if payload.email is not None
            else existing["email"]
        )
        new_password = (
            hash_password(payload.password)
            if payload.password is not None
            else existing["password"]
        )
        new_role = payload.role.strip() if payload.role is not None else existing["role"]

        try:
            conn.execute(
                "UPDATE users SET name = ?, email = ?, password = ?, role = ? WHERE id = ?",
                (new_name, new_email, new_password, new_role, user_id),
            )
            conn.commit()
        except sqlite3.IntegrityError:
            raise HTTPException(status_code=409, detail="Email already exists")

        updated = conn.execute(
            "SELECT id, name, email, role, created_at FROM users WHERE id = ?",
            (user_id,),
        ).fetchone()
        return dict(updated)


@app.delete("/users/{user_id}")
def delete_user(user_id: int):
    with get_db() as conn:
        cursor = conn.execute("DELETE FROM users WHERE id = ?", (user_id,))
        conn.commit()
        if cursor.rowcount == 0:
            raise HTTPException(status_code=404, detail="User not found")
        return {"deleted": True, "id": user_id}


if __name__ == "__main__":
    import uvicorn

    init_db()
    uvicorn.run(app, host=HOST, port=PORT, workers=1)
