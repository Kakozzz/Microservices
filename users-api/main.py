import hashlib
import os
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Optional

import boto3
from boto3.dynamodb.conditions import Attr
from botocore.exceptions import ClientError
from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

HOST = os.getenv("HOST", "0.0.0.0")
PORT = int(os.getenv("PORT", "8000"))
DB_TYPE = os.getenv("DB_TYPE", "sqlite").strip().lower()
DB_PATH = os.getenv("DB_PATH", "/data/users.db")
DYNAMODB_TABLE = os.getenv("DYNAMODB_TABLE", "users_table")
AWS_REGION = os.getenv("AWS_REGION") or os.getenv("AWS_DEFAULT_REGION") or "us-east-1"
DYNAMODB_ENDPOINT = os.getenv("DYNAMODB_ENDPOINT", "").strip() or None

app = FastAPI(title="Users API", version="1.1.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

_dynamo_table = None


def now_utc() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")


def hash_password(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def get_dynamo_table():
    global _dynamo_table
    if _dynamo_table is None:
        kwargs = {"region_name": AWS_REGION}
        if DYNAMODB_ENDPOINT:
            kwargs["endpoint_url"] = DYNAMODB_ENDPOINT
            kwargs.setdefault("aws_access_key_id", os.getenv("AWS_ACCESS_KEY_ID", "local"))
            kwargs.setdefault("aws_secret_access_key", os.getenv("AWS_SECRET_ACCESS_KEY", "local"))
        resource = boto3.resource("dynamodb", **kwargs)
        _dynamo_table = resource.Table(DYNAMODB_TABLE)
    return _dynamo_table


def init_db() -> None:
    if DB_TYPE == "dynamodb":
        get_dynamo_table()
        return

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


def dynamo_next_id() -> int:
    resp = get_dynamo_table().update_item(
        Key={"id": "__counter__"},
        UpdateExpression="ADD seq :inc",
        ExpressionAttributeValues={":inc": 1},
        ReturnValues="UPDATED_NEW",
    )
    return int(resp["Attributes"]["seq"])


def dynamo_scan_users() -> list[dict]:
    table = get_dynamo_table()
    items = []
    kwargs = {}
    while True:
        resp = table.scan(**kwargs)
        for item in resp.get("Items", []):
            if item.get("id") == "__counter__":
                continue
            items.append(
                {
                    "id": int(item["id"]),
                    "name": item["name"],
                    "email": item["email"],
                    "role": item.get("role", "user"),
                    "created_at": item.get("created_at", ""),
                }
            )
        last_key = resp.get("LastEvaluatedKey")
        if not last_key:
            break
        kwargs["ExclusiveStartKey"] = last_key
    items.sort(key=lambda u: u["id"])
    return items


def dynamo_email_exists(email: str, exclude_id: Optional[int] = None) -> bool:
    table = get_dynamo_table()
    resp = table.scan(FilterExpression=Attr("email").eq(email) & Attr("id").ne("__counter__"))
    for item in resp.get("Items", []):
        if exclude_id is None or str(exclude_id) != item.get("id"):
            return True
    return False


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
    payload = {
        "status": "ok",
        "service": "users-api",
        "db_type": DB_TYPE,
    }
    if DB_TYPE == "dynamodb":
        payload["table"] = DYNAMODB_TABLE
        payload["region"] = AWS_REGION
    else:
        payload["db_path"] = DB_PATH
    return payload


@app.get("/users")
def list_users():
    if DB_TYPE == "dynamodb":
        try:
            users = dynamo_scan_users()
            return {"users": users, "count": len(users)}
        except ClientError as exc:
            raise HTTPException(status_code=500, detail=str(exc))

    with get_db() as conn:
        rows = conn.execute(
            "SELECT id, name, email, role, created_at FROM users ORDER BY id ASC"
        ).fetchall()
        return {"users": [dict(r) for r in rows], "count": len(rows)}


@app.get("/users/{user_id}")
def get_user(user_id: int):
    if DB_TYPE == "dynamodb":
        if user_id <= 0:
            raise HTTPException(status_code=404, detail="User not found")
        try:
            resp = get_dynamo_table().get_item(Key={"id": str(user_id)})
        except ClientError as exc:
            raise HTTPException(status_code=500, detail=str(exc))
        item = resp.get("Item")
        if not item:
            raise HTTPException(status_code=404, detail="User not found")
        return {
            "id": int(item["id"]),
            "name": item["name"],
            "email": item["email"],
            "role": item.get("role", "user"),
            "created_at": item.get("created_at", ""),
        }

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
    clean_name = payload.name.strip()
    clean_email = payload.email.strip().lower()
    hashed_pw = hash_password(payload.password)
    clean_role = payload.role.strip()

    if DB_TYPE == "dynamodb":
        try:
            if dynamo_email_exists(clean_email):
                raise HTTPException(status_code=409, detail="Email already exists")
            new_id = dynamo_next_id()
            created_at = now_utc()
            get_dynamo_table().put_item(
                Item={
                    "id": str(new_id),
                    "name": clean_name,
                    "email": clean_email,
                    "password": hashed_pw,
                    "role": clean_role,
                    "created_at": created_at,
                }
            )
            return {
                "id": new_id,
                "name": clean_name,
                "email": clean_email,
                "role": clean_role,
                "created_at": created_at,
            }
        except HTTPException:
            raise
        except ClientError as exc:
            raise HTTPException(status_code=500, detail=str(exc))

    with get_db() as conn:
        try:
            cursor = conn.execute(
                "INSERT INTO users (name, email, password, role) VALUES (?, ?, ?, ?)",
                (clean_name, clean_email, hashed_pw, clean_role),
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
    if DB_TYPE == "dynamodb":
        if user_id <= 0:
            raise HTTPException(status_code=404, detail="User not found")
        try:
            table = get_dynamo_table()
            resp = table.get_item(Key={"id": str(user_id)})
            existing = resp.get("Item")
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
                else existing.get("password", "")
            )
            new_role = payload.role.strip() if payload.role is not None else existing.get("role", "user")

            if new_email != existing["email"] and dynamo_email_exists(new_email, exclude_id=user_id):
                raise HTTPException(status_code=409, detail="Email already exists")

            table.put_item(
                Item={
                    "id": str(user_id),
                    "name": new_name,
                    "email": new_email,
                    "password": new_password,
                    "role": new_role,
                    "created_at": existing.get("created_at", now_utc()),
                }
            )
            return {
                "id": user_id,
                "name": new_name,
                "email": new_email,
                "role": new_role,
                "created_at": existing.get("created_at", ""),
            }
        except HTTPException:
            raise
        except ClientError as exc:
            raise HTTPException(status_code=500, detail=str(exc))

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
    if DB_TYPE == "dynamodb":
        if user_id <= 0:
            raise HTTPException(status_code=404, detail="User not found")
        try:
            resp = get_dynamo_table().delete_item(
                Key={"id": str(user_id)},
                ReturnValues="ALL_OLD",
            )
        except ClientError as exc:
            raise HTTPException(status_code=500, detail=str(exc))
        if "Attributes" not in resp:
            raise HTTPException(status_code=404, detail="User not found")
        return {"deleted": True, "id": user_id}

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
