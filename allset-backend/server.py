#!/usr/bin/env python3
"""AllSet's persistent local API and Devnet payment coordinator."""
from __future__ import annotations

import hashlib
import base64
from contextlib import contextmanager
import json
import os
import re
import secrets
import sqlite3
import time
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlparse

ROOT = Path(__file__).resolve().parent


def load_env_file(path: Path) -> None:
    """Load simple KEY=VALUE settings without overriding the process environment."""
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except FileNotFoundError:
        return

    for raw_line in lines:
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[7:].lstrip()
        key, separator, value = line.partition("=")
        key = key.strip()
        if not separator or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
            continue
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        os.environ.setdefault(key, value)


load_env_file(ROOT / ".env")
DATA_DIR = Path(os.environ.get("ALLSET_DATA_DIR", ROOT / "data"))
DB_PATH = Path(os.environ.get("ALLSET_DB_PATH", DATA_DIR / "allset.sqlite3"))
HOST = os.environ.get("ALLSET_HOST", "0.0.0.0")
PORT = int(os.environ.get("ALLSET_PORT", "8787"))
TOKEN_TTL = 60 * 60 * 24 * 30
MAX_BODY = 1024 * 1024


def now() -> int:
    return int(time.time())


def connect() -> sqlite3.Connection:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(DB_PATH, timeout=15, isolation_level=None)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA foreign_keys = ON")
    db.execute("PRAGMA journal_mode = WAL")
    return db


@contextmanager
def database():
    db = connect()
    try:
        with db:
            yield db
    finally:
        db.close()


def initialize() -> None:
    with database() as db:
        db.executescript("""
        CREATE TABLE IF NOT EXISTS users (
            id TEXT PRIMARY KEY, name TEXT NOT NULL, email TEXT NOT NULL UNIQUE,
            password_salt TEXT NOT NULL, password_hash TEXT NOT NULL,
            wallet_address TEXT, created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS sessions (
            token_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            expires_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS groups (
            id TEXT PRIMARY KEY, name TEXT NOT NULL, owner_id TEXT NOT NULL REFERENCES users(id),
            created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS group_members (
            group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            joined_at INTEGER NOT NULL, PRIMARY KEY(group_id, user_id)
        );
        CREATE TABLE IF NOT EXISTS chat_messages (
            id TEXT PRIMARY KEY, group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id), body TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS bills (
            id TEXT PRIMARY KEY, public_code TEXT NOT NULL UNIQUE,
            merchant_name TEXT NOT NULL, merchant_location TEXT NOT NULL DEFAULT '',
            merchant_wallet TEXT, table_label TEXT NOT NULL DEFAULT '', currency TEXT NOT NULL DEFAULT 'TRY',
            status TEXT NOT NULL DEFAULT 'open', split_mode TEXT,
            total_minor INTEGER NOT NULL, owner_id TEXT NOT NULL REFERENCES users(id),
            session_owner_id TEXT REFERENCES users(id),
            created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
            requests_created_at INTEGER, settled_at INTEGER, closed_at INTEGER,
            escrow_address TEXT, escrow_init_signature TEXT, chain_status TEXT,
            chain_paid_minor INTEGER NOT NULL DEFAULT 0, chain_refunded_minor INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS bill_items (
            id TEXT PRIMARY KEY, bill_id TEXT NOT NULL REFERENCES bills(id) ON DELETE CASCADE,
            name TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity > 0),
            unit_price_minor INTEGER NOT NULL CHECK(unit_price_minor >= 0)
        );
        CREATE TABLE IF NOT EXISTS bill_participants (
            bill_id TEXT NOT NULL REFERENCES bills(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id), amount_minor INTEGER NOT NULL CHECK(amount_minor >= 0),
            status TEXT NOT NULL DEFAULT 'requested', PRIMARY KEY(bill_id, user_id)
        );
        CREATE TABLE IF NOT EXISTS item_assignments (
            item_id TEXT NOT NULL REFERENCES bill_items(id) ON DELETE CASCADE,
            unit_index INTEGER NOT NULL CHECK(unit_index >= 0),
            user_id TEXT NOT NULL REFERENCES users(id),
            PRIMARY KEY(item_id, unit_index)
        );
        CREATE TABLE IF NOT EXISTS payment_requests (
            id TEXT PRIMARY KEY, bill_id TEXT NOT NULL REFERENCES bills(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id), amount_minor INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL,
            UNIQUE(bill_id, user_id)
        );
        CREATE TABLE IF NOT EXISTS payments (
            id TEXT PRIMARY KEY, bill_id TEXT NOT NULL REFERENCES bills(id),
            user_id TEXT NOT NULL REFERENCES users(id), amount_minor INTEGER NOT NULL,
            tx_signature TEXT NOT NULL UNIQUE, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS refunds (
            id TEXT PRIMARY KEY, payment_id TEXT NOT NULL UNIQUE REFERENCES payments(id),
            tx_signature TEXT UNIQUE, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS wallet_challenges (
            id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            wallet_address TEXT NOT NULL, message TEXT NOT NULL, expires_at INTEGER NOT NULL,
            used_at INTEGER
        );
        CREATE INDEX IF NOT EXISTS idx_bill_owner ON bills(owner_id, created_at DESC);
        CREATE INDEX IF NOT EXISTS idx_group_member_user ON group_members(user_id);
        CREATE INDEX IF NOT EXISTS idx_chat_group_time ON chat_messages(group_id, created_at, id);
        CREATE INDEX IF NOT EXISTS idx_requests_user ON payment_requests(user_id, status);
        """)
        columns = {row[1] for row in db.execute("PRAGMA table_info(bills)")}
        for name in ("escrow_address", "escrow_init_signature", "chain_status", "chain_paid_minor", "chain_refunded_minor"):
            if name not in columns:
                sql_type = "INTEGER NOT NULL DEFAULT 0" if name.endswith("_minor") else "TEXT"
                db.execute(f"ALTER TABLE bills ADD COLUMN {name} {sql_type}")
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_users_wallet ON users(wallet_address) WHERE wallet_address IS NOT NULL")


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        self.status, self.message = status, message


def clean_text(value: object, field: str, limit: int, *, required: bool = True) -> str:
    if not isinstance(value, str):
        raise ApiError(400, f"{field} must be text.")
    value = value.strip()
    if required and not value:
        raise ApiError(400, f"{field} cannot be empty.")
    if len(value) > limit:
        raise ApiError(400, f"{field} cannot be longer than {limit} characters.")
    return value


def row_dict(row: sqlite3.Row | None):
    return dict(row) if row is not None else None


def decode_base58(value: str) -> bytes:
    alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    number = 0
    for char in value:
        try: number = number * 58 + alphabet.index(char)
        except ValueError as exc: raise ValueError("invalid base58") from exc
    raw = number.to_bytes((number.bit_length() + 7) // 8, "big") if number else b""
    return b"\0" * (len(value) - len(value.lstrip("1"))) + raw


class Handler(BaseHTTPRequestHandler):
    server_version = "AllSetAPI/1.0"

    def log_message(self, fmt, *args):
        print(f"[{self.log_date_time_string()}] {self.address_string()} {fmt % args}")

    def send_json(self, status: int, value: object) -> None:
        raw = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def body(self) -> dict:
        length = int(self.headers.get("Content-Length", "0"))
        if length > MAX_BODY:
            raise ApiError(413, "Request is too large.")
        try:
            value = json.loads(self.rfile.read(length) or b"{}")
        except (json.JSONDecodeError, UnicodeDecodeError):
            raise ApiError(400, "Invalid JSON.")
        if not isinstance(value, dict):
            raise ApiError(400, "Request body must be a JSON object.")
        return value

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        self.end_headers()

    def do_GET(self): self.dispatch("GET")
    def do_POST(self): self.dispatch("POST")
    def do_DELETE(self): self.dispatch("DELETE")

    def dispatch(self, method: str):
        try:
            path = unquote(urlparse(self.path).path).rstrip("/") or "/"
            with database() as db:
                if path == "/health" and method == "GET":
                    return self.send_json(200, {"status": "ok", "service": "allset-api", "database": "sqlite"})
                if path == "/api/auth/register" and method == "POST":
                    return self.register(db)
                if path == "/api/auth/login" and method == "POST":
                    return self.login(db)
                if path.startswith("/api/"):
                    user = self.require_user(db)
                    if path == "/api/me" and method == "GET": return self.me(db, user)
                    if path == "/api/groups" and method == "GET": return self.list_groups(db, user)
                    if path == "/api/groups" and method == "POST": return self.create_group(db, user)
                    match = re.fullmatch(r"/api/groups/([^/]+)/messages", path)
                    if match and method == "GET": return self.list_chat_messages(db, user, match.group(1))
                    if match and method == "POST": return self.create_chat_message(db, user, match.group(1))
                    match = re.fullmatch(r"/api/groups/([^/]+)/members", path)
                    if match and method == "POST": return self.add_group_member(db, user, match.group(1))
                    if match and method == "DELETE": return self.remove_group_member(db, user, match.group(1))
                    if path == "/api/bills" and method == "GET": return self.list_bills(db, user)
                    if path == "/api/bills" and method == "POST": return self.create_bill(db, user)
                    if path == "/api/wallet/challenge" and method == "POST": return self.wallet_challenge(db, user)
                    if path == "/api/wallet" and method == "POST": return self.link_wallet(db, user)
                    if path == "/api/wallet" and method == "DELETE": return self.unlink_wallet(db, user)
                    if path == "/api/solana/broadcast" and method == "POST": return self.broadcast_solana_transaction(db, user)
                    match = re.fullmatch(r"/api/bills/([^/]+)/escrow(?:/(initialize|deposit|settle|refund|confirm))?", path)
                    if match and method in ("GET", "POST"):
                        return self.escrow_action(db, user, match.group(1), match.group(2), method)
                    match = re.fullmatch(r"/api/bills/([^/]+)/split", path)
                    if match and method == "POST": return self.create_split(db, user, match.group(1))
                    match = re.fullmatch(r"/api/bills/([^/]+)", path)
                    if match and method == "GET": return self.bill_detail(db, user, match.group(1))
                    match = re.fullmatch(r"/api/payments/requests", path)
                    if match and method == "GET": return self.my_requests(db, user)
                    raise ApiError(404, "This address was not found.")
                if path.startswith("/public/bills/") and method == "GET":
                    return self.public_bill(db, path.removeprefix("/public/bills/"))
                raise ApiError(404, "This address was not found.")
        except ApiError as e:
            self.send_json(e.status, {"error": e.message})
        except sqlite3.IntegrityError as e:
            message = "This record already exists or the submitted information is invalid."
            if "users.email" in str(e): message = "An account with this email already exists."
            self.send_json(409, {"error": message})
        except Exception as e:
            print("API error:", repr(e))
            self.send_json(500, {"error": "A server error occurred."})

    def require_user(self, db):
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            raise ApiError(401, "Sign in to continue.")
        token_hash = hashlib.sha256(auth[7:].encode()).hexdigest()
        row = db.execute("SELECT u.* FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token_hash=? AND s.expires_at>?", (token_hash, now())).fetchone()
        if not row: raise ApiError(401, "Your session has expired. Please sign in again.")
        return row

    def issue_session(self, db, user_id: str):
        token = secrets.token_urlsafe(40)
        db.execute("INSERT INTO sessions(token_hash,user_id,expires_at) VALUES(?,?,?)", (hashlib.sha256(token.encode()).hexdigest(), user_id, now()+TOKEN_TTL))
        return token

    def user_payload(self, user):
        return {"id": user["id"], "name": user["name"], "email": user["email"], "walletAddress": user["wallet_address"]}

    def register(self, db):
        data = self.body()
        name = clean_text(data.get("name"), "Name", 60)
        email = clean_text(data.get("email"), "Email", 254).lower()
        password = data.get("password")
        if not re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+", email): raise ApiError(400, "Enter a valid email address.")
        if not isinstance(password, str) or len(password) < 10: raise ApiError(400, "Password must be at least 10 characters.")
        uid, salt = str(uuid.uuid4()), secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 240_000).hex()
        db.execute("INSERT INTO users(id,name,email,password_salt,password_hash,created_at) VALUES(?,?,?,?,?,?)", (uid,name,email,salt.hex(),digest,now()))
        group_id = str(uuid.uuid4())
        db.execute("INSERT INTO groups(id,name,owner_id,created_at) VALUES(?,?,?,?)", (group_id,"My Friends",uid,now()))
        db.execute("INSERT INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)", (group_id,uid,now()))
        user = db.execute("SELECT * FROM users WHERE id=?",(uid,)).fetchone()
        self.send_json(201,{"token":self.issue_session(db,uid),"user":self.user_payload(user),"defaultGroupId":group_id})

    def login(self, db):
        data=self.body(); email=clean_text(data.get("email"),"Email",254).lower(); password=data.get("password")
        row=db.execute("SELECT * FROM users WHERE email=?",(email,)).fetchone()
        if not row or not isinstance(password,str) or hashlib.pbkdf2_hmac("sha256",password.encode(),bytes.fromhex(row["password_salt"]),240_000).hex()!=row["password_hash"]:
            raise ApiError(401,"Incorrect email or password.")
        self.send_json(200,{"token":self.issue_session(db,row["id"]),"user":self.user_payload(row)})

    def me(self,db,user): self.send_json(200,{"user":self.user_payload(user)})

    def list_groups(self,db,user):
        rows=db.execute("""SELECT g.id,g.name,g.owner_id,g.created_at,COUNT(gm.user_id) member_count
          FROM groups g JOIN group_members mine ON mine.group_id=g.id AND mine.user_id=?
          JOIN group_members gm ON gm.group_id=g.id GROUP BY g.id ORDER BY g.created_at DESC""",(user["id"],)).fetchall()
        result=[]
        for g in rows:
            members=db.execute("SELECT u.id,u.name,u.email,u.wallet_address FROM group_members gm JOIN users u ON u.id=gm.user_id WHERE gm.group_id=? ORDER BY gm.joined_at",(g["id"],)).fetchall()
            result.append({"id":g["id"],"name":g["name"],"ownerId":g["owner_id"],"memberCount":g["member_count"],"members":[self.user_payload(m) for m in members]})
        self.send_json(200,{"groups":result})

    def create_group(self,db,user):
        name=clean_text(self.body().get("name"),"Group name",60); gid=str(uuid.uuid4())
        db.execute("INSERT INTO groups(id,name,owner_id,created_at) VALUES(?,?,?,?)",(gid,name,user["id"],now()))
        db.execute("INSERT INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)",(gid,user["id"],now()))
        self.send_json(201,{"group":{"id":gid,"name":name,"ownerId":user["id"],"memberCount":1,"members":[self.user_payload(user)]}})

    def require_group_member(self, db, user, gid):
        member = db.execute("SELECT 1 FROM group_members WHERE group_id=? AND user_id=?", (gid, user["id"])).fetchone()
        if not member:
            raise ApiError(403, "You are not a member of this group.")

    def list_chat_messages(self, db, user, gid):
        self.require_group_member(db, user, gid)
        rows = db.execute("""SELECT m.id,m.group_id,m.user_id,m.body,m.created_at,u.name sender_name
            FROM chat_messages m JOIN users u ON u.id=m.user_id
            WHERE m.group_id=? ORDER BY m.created_at DESC,m.rowid DESC LIMIT 200""", (gid,)).fetchall()
        messages = [dict(row) for row in reversed(rows)]
        self.send_json(200, {"messages": messages})

    def create_chat_message(self, db, user, gid):
        self.require_group_member(db, user, gid)
        body = clean_text(self.body().get("body"), "Message", 2000)
        message_id = str(uuid.uuid4())
        created_at = now()
        db.execute("INSERT INTO chat_messages(id,group_id,user_id,body,created_at) VALUES(?,?,?,?,?)",
                   (message_id, gid, user["id"], body, created_at))
        self.send_json(201, {"message": {"id": message_id, "group_id": gid, "user_id": user["id"],
                                         "sender_name": user["name"], "body": body, "created_at": created_at}})

    def group_owner(self,db,user,gid):
        g=db.execute("SELECT * FROM groups WHERE id=?",(gid,)).fetchone()
        if not g: raise ApiError(404,"Group not found.")
        if g["owner_id"]!=user["id"]: raise ApiError(403,"Only the group owner can manage this group.")
        return g

    def add_group_member(self,db,user,gid):
        self.group_owner(db,user,gid); email=clean_text(self.body().get("email"),"Email",254).lower()
        target=db.execute("SELECT id,name,email,wallet_address FROM users WHERE email=?",(email,)).fetchone()
        if not target: raise ApiError(404,"No account is registered with this email address.")
        db.execute("INSERT OR IGNORE INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)",(gid,target["id"],now()))
        self.send_json(200,{"member":self.user_payload(target)})

    def remove_group_member(self,db,user,gid):
        self.group_owner(db,user,gid); target_id=self.body().get("userId")
        if target_id==user["id"]: raise ApiError(400,"The group owner cannot remove themselves.")
        db.execute("DELETE FROM group_members WHERE group_id=? AND user_id=?",(gid,target_id)); self.send_json(200,{"removed":True})

    def create_bill(self,db,user):
        data=self.body(); merchant=clean_text(data.get("merchantName"),"Business name",100)
        location=clean_text(data.get("merchantLocation", ""),"Location",120,required=False)
        table=clean_text(data.get("tableLabel", ""),"Table",40,required=False)
        submitted_wallet=clean_text(data.get("merchantWallet", ""),"Business wallet",64,required=False) or None
        if submitted_wallet and submitted_wallet != user["wallet_address"]:
            raise ApiError(400,"The business wallet must match the wallet you linked to your account by signing.")
        wallet=user["wallet_address"]
        items=data.get("items")
        if not isinstance(items,list) or not items or len(items)>100: raise ApiError(400,"Add 1–100 items to the bill.")
        total=0; normalized=[]
        for item in items:
            if not isinstance(item,dict): raise ApiError(400,"Invalid item details.")
            title=clean_text(item.get("name"),"Item name",100)
            qty=item.get("quantity"); price=item.get("unitPriceMinor")
            if not isinstance(qty,int) or qty<1 or qty>500 or not isinstance(price,int) or price<0 or price>100_000_000:
                raise ApiError(400,"Invalid item quantity or price in minor currency units.")
            total+=qty*price; normalized.append((str(uuid.uuid4()),title,qty,price))
        if total<=0 or total>2_000_000_000: raise ApiError(400,"Invalid bill total.")
        bid=str(uuid.uuid4()); code=secrets.token_urlsafe(12).replace("-","").replace("_","")[:16].upper()
        expiry=data.get("expiresInMinutes",30)
        if not isinstance(expiry,int) or not 5<=expiry<=240: raise ApiError(400,"Payment time must be between 5 and 240 minutes.")
        db.execute("INSERT INTO bills(id,public_code,merchant_name,merchant_location,merchant_wallet,table_label,total_minor,owner_id,created_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?)",(bid,code,merchant,location,wallet,table,total,user["id"],now(),now()+expiry*60))
        for iid,title,qty,price in normalized: db.execute("INSERT INTO bill_items(id,bill_id,name,quantity,unit_price_minor) VALUES(?,?,?,?,?)",(iid,bid,title,qty,price))
        self.send_json(201,{"bill":self.bill_payload(db,bid),"qrPayload":f"allset://bill/{code}"})

    def bill_payload(self,db,bid):
        bill=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not bill: return None
        items=db.execute("SELECT id,name,quantity,unit_price_minor FROM bill_items WHERE bill_id=? ORDER BY rowid",(bid,)).fetchall()
        participants=db.execute("""SELECT p.user_id,p.amount_minor,p.status,u.name,u.email,u.wallet_address FROM bill_participants p JOIN users u ON u.id=p.user_id WHERE p.bill_id=?""",(bid,)).fetchall()
        assignments=db.execute("SELECT item_id,unit_index,user_id FROM item_assignments WHERE item_id IN (SELECT id FROM bill_items WHERE bill_id=?)",(bid,)).fetchall()
        if bill["escrow_address"]:
            paid=max(0,bill["chain_paid_minor"]-bill["chain_refunded_minor"])
        else:
            paid=db.execute("""SELECT MAX(0,COALESCE((SELECT SUM(amount_minor) FROM payments WHERE bill_id=? AND status='confirmed'),0)-COALESCE((SELECT SUM(p.amount_minor) FROM refunds r JOIN payments p ON p.id=r.payment_id WHERE p.bill_id=? AND r.status='confirmed'),0)) n""",(bid,bid)).fetchone()["n"]
        return {"id":bill["id"],"code":bill["public_code"],"merchantName":bill["merchant_name"],"merchantLocation":bill["merchant_location"],"merchantWallet":bill["merchant_wallet"],"tableLabel":bill["table_label"],"currency":bill["currency"],"status":bill["status"],"splitMode":bill["split_mode"],"totalMinor":bill["total_minor"],"paidMinor":paid,"remainingMinor":max(0,bill["total_minor"]-paid),"createdAt":bill["created_at"],"expiresAt":bill["expires_at"],"requestsCreated":bool(bill["requests_created_at"]),"escrowAddress":bill["escrow_address"],"chainStatus":bill["chain_status"],"items":[{"id":i["id"],"name":i["name"],"quantity":i["quantity"],"unitPriceMinor":i["unit_price_minor"]} for i in items],"participants":[{"userId":p["user_id"],"name":p["name"],"email":p["email"],"walletAddress":p["wallet_address"],"amountMinor":p["amount_minor"],"status":p["status"]} for p in participants],"assignments":[{"itemId":a["item_id"],"unitIndex":a["unit_index"],"userId":a["user_id"]} for a in assignments]}

    def list_bills(self,db,user):
        rows=db.execute("SELECT id FROM bills WHERE owner_id=? ORDER BY created_at DESC LIMIT 100",(user["id"],)).fetchall()
        escrow_rows=[db.execute("SELECT * FROM bills WHERE id=?",(row["id"],)).fetchone() for row in rows]
        if any(bill["escrow_address"] for bill in escrow_rows):
            chain=self._chain()
            for bill in escrow_rows:
                if bill["escrow_address"]:
                    try: self._sync_chain_state(db,bill,chain.read_escrow(bill["escrow_address"],chain.bill_hash(bill["id"])))
                    except chain.ChainError: pass
        self.send_json(200,{"bills":[self.bill_payload(db,r["id"]) for r in rows]})

    def bill_for_user(self,db,user,bid):
        b=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not b: raise ApiError(404,"Bill not found.")
        participant=db.execute("SELECT 1 FROM bill_participants WHERE bill_id=? AND user_id=?",(bid,user["id"])).fetchone()
        if b["owner_id"]!=user["id"] and not participant: raise ApiError(403,"You do not have permission to view this bill.")
        return b

    def bill_detail(self,db,user,bid):
        self.bill_for_user(db,user,bid); self.send_json(200,{"bill":self.bill_payload(db,bid)})

    def public_bill(self,db,code):
        row=db.execute("SELECT id FROM bills WHERE public_code=?",(code.upper(),)).fetchone()
        if not row: raise ApiError(404,"No bill matches this QR code.")
        bill=self.bill_payload(db,row["id"])
        bill.pop("participants",None); bill.pop("assignments",None)
        self.send_json(200,{"bill":bill})

    def create_split(self,db,user,bid):
        data=self.body(); bill=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not bill: raise ApiError(404,"Bill not found.")
        if now() >= bill["expires_at"]: raise ApiError(409,"The payment period for this bill has expired.")
        if bill["status"]!="open" or bill["requests_created_at"]: raise ApiError(409,"Payment requests for this bill are locked.")
        if bill["session_owner_id"] not in (None,user["id"]): raise ApiError(409,"Someone else has started a payment session for this bill.")
        mode=data.get("mode"); participant_ids=data.get("participantIds")
        if mode not in ("equal","items") or not isinstance(participant_ids,list) or not participant_ids or len(set(participant_ids))!=len(participant_ids): raise ApiError(400,"Invalid split method or participants.")
        if len(participant_ids)>40: raise ApiError(400,"You can select up to 40 people.")
        placeholders=",".join("?" for _ in participant_ids)
        valid=db.execute(f"SELECT user_id FROM group_members WHERE user_id IN ({placeholders})",participant_ids).fetchall()
        valid_ids={r["user_id"] for r in valid}
        if valid_ids!=set(participant_ids): raise ApiError(400,"One of the participants is not a registered user.")
        group_check=db.execute("SELECT a.group_id FROM group_members a JOIN group_members b ON a.group_id=b.group_id WHERE a.user_id=? AND b.user_id IN ("+placeholders+") GROUP BY a.group_id HAVING COUNT(DISTINCT b.user_id)=? LIMIT 1",(user["id"],*participant_ids,len(participant_ids))).fetchone()
        if not group_check: raise ApiError(400,"Everyone selected must belong to the same group.")
        items=db.execute("SELECT * FROM bill_items WHERE bill_id=? ORDER BY rowid",(bid,)).fetchall()
        assignments=data.get("assignments",[]); shares={uid:0 for uid in participant_ids}
        db.execute("BEGIN IMMEDIATE")
        try:
            current=db.execute("SELECT requests_created_at,session_owner_id,status FROM bills WHERE id=?",(bid,)).fetchone()
            if current["status"]!="open" or current["requests_created_at"] or current["session_owner_id"] not in (None,user["id"]):
                raise ApiError(409,"Someone else has started a payment session for this bill.")
            db.execute("DELETE FROM item_assignments WHERE item_id IN (SELECT id FROM bill_items WHERE bill_id=?)",(bid,))
            if mode=="equal":
                base,remainder=divmod(bill["total_minor"],len(participant_ids))
                for index,uid in enumerate(participant_ids): shares[uid]=base+(1 if index<remainder else 0)
            else:
                if not isinstance(assignments,list): raise ApiError(400,"Invalid item assignments.")
                by_key={}
                for a in assignments:
                    if not isinstance(a,dict): raise ApiError(400,"Invalid item assignment.")
                    key=(a.get("itemId"),a.get("unitIndex"))
                    if key in by_key: raise ApiError(400,"The same item unit cannot be assigned twice.")
                    by_key[key]=a.get("userId")
                for item in items:
                    for unit in range(item["quantity"]):
                        owner=by_key.get((item["id"],unit))
                        if owner not in shares: raise ApiError(400,"Assign every item unit to a selected person.")
                        shares[owner]+=item["unit_price_minor"]
                        db.execute("INSERT INTO item_assignments(item_id,unit_index,user_id) VALUES(?,?,?)",(item["id"],unit,owner))
                if sum(shares.values())!=bill["total_minor"]: raise ApiError(400,"The participants’ shares do not add up to the bill total.")
            db.execute("DELETE FROM bill_participants WHERE bill_id=?",(bid,))
            db.execute("DELETE FROM payment_requests WHERE bill_id=?",(bid,))
            for uid,amount in shares.items():
                db.execute("INSERT INTO bill_participants(bill_id,user_id,amount_minor,status) VALUES(?,?,?,'requested')",(bid,uid,amount))
                db.execute("INSERT INTO payment_requests(id,bill_id,user_id,amount_minor,status,created_at) VALUES(?,?,?,?,'pending',?)",(str(uuid.uuid4()),bid,uid,amount,now()))
            db.execute("UPDATE bills SET split_mode=?,session_owner_id=?,requests_created_at=? WHERE id=?",(mode,user["id"],now(),bid))
            db.execute("COMMIT")
        except Exception:
            db.execute("ROLLBACK")
            raise
        self.send_json(201,{"bill":self.bill_payload(db,bid)})

    def my_requests(self,db,user):
        rows=db.execute("""SELECT pr.id request_id,pr.amount_minor,pr.status request_status,pr.created_at,b.id,b.public_code,b.merchant_name,b.total_minor,b.expires_at,b.status bill_status
          FROM payment_requests pr JOIN bills b ON b.id=pr.bill_id WHERE pr.user_id=? ORDER BY pr.created_at DESC LIMIT 100""",(user["id"],)).fetchall()
        escrow_bills=[db.execute("SELECT * FROM bills WHERE id=?",(row["id"],)).fetchone() for row in rows]
        if any(bill["escrow_address"] for bill in escrow_bills):
            chain=self._chain()
            for bill in escrow_bills:
                if bill["escrow_address"]:
                    try: self._sync_chain_state(db,bill,chain.read_escrow(bill["escrow_address"],chain.bill_hash(bill["id"])))
                    except chain.ChainError: pass
        rows=db.execute("""SELECT pr.id request_id,pr.amount_minor,pr.status request_status,pr.created_at,b.id,b.public_code,b.merchant_name,b.total_minor,b.expires_at,b.status bill_status
          FROM payment_requests pr JOIN bills b ON b.id=pr.bill_id WHERE pr.user_id=? ORDER BY pr.created_at DESC LIMIT 100""",(user["id"],)).fetchall()
        requests=[]
        for r in rows:
            assigned=db.execute("""SELECT i.name,COUNT(*) quantity,SUM(i.unit_price_minor) total_minor
                FROM item_assignments a JOIN bill_items i ON i.id=a.item_id
                WHERE i.bill_id=? AND a.user_id=? GROUP BY i.id,i.name ORDER BY MIN(i.rowid)""",(r["id"],user["id"])).fetchall()
            requests.append({"id":r["request_id"],"amountMinor":r["amount_minor"],"status":r["request_status"],"createdAt":r["created_at"],"billId":r["id"],"billCode":r["public_code"],"merchantName":r["merchant_name"],"billTotalMinor":r["total_minor"],"expiresAt":r["expires_at"],"billStatus":r["bill_status"],"items":[{"name":item["name"],"quantity":item["quantity"],"totalMinor":item["total_minor"]} for item in assigned]})
        self.send_json(200,{"requests":requests})

    def broadcast_solana_transaction(self,db,user):
        data=self.body()
        transaction=clean_text(data.get("transaction"),"Signed transaction",2000)
        try:
            raw=base64.b64decode(transaction,validate=True)
        except (ValueError,base64.binascii.Error) as exc:
            raise ApiError(400,"The signed Solana transaction has invalid Base64 encoding.") from exc
        if not 65<=len(raw)<=1232:
            raise ApiError(400,"The signed Solana transaction has an invalid size.")
        chain=self._chain()
        try: signature=chain.broadcast_transaction(transaction)
        except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
        self.send_json(200,{"signature":signature,"submitted":True,"cluster":"devnet"})

    def link_wallet(self,db,user):
        data=self.body(); address=clean_text(data.get("address"),"Wallet address",64)
        challenge_id=clean_text(data.get("challengeId"),"Verification challenge",64)
        signature=clean_text(data.get("signature"),"Wallet signature",100)
        challenge=db.execute("SELECT * FROM wallet_challenges WHERE id=? AND user_id=?",(challenge_id,user["id"])).fetchone()
        if not challenge or challenge["used_at"] is not None or challenge["expires_at"]<now() or challenge["wallet_address"]!=address:
            raise ApiError(400,"The wallet verification challenge expired. Please try again.")
        try:
            from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
            public_key=decode_base58(address)
            signature_bytes=decode_base58(signature)
            if len(signature_bytes)!=64: raise ValueError("signature length")
            Ed25519PublicKey.from_public_bytes(public_key).verify(signature_bytes,challenge["message"].encode("utf-8"))
        except ImportError as exc:
            raise ApiError(503,"Wallet verification components are missing. Run start.command again.") from exc
        except Exception as exc:
            raise ApiError(400,"The wallet signature could not be verified.") from exc
        current=db.execute("SELECT wallet_address FROM users WHERE id=?",(user["id"],)).fetchone()["wallet_address"]
        if current and current!=address:
            active=db.execute("""SELECT 1 FROM payment_requests pr JOIN bills b ON b.id=pr.bill_id
                WHERE pr.user_id=? AND pr.status IN ('pending','paid') AND b.status NOT IN ('settled','refunded') LIMIT 1""",(user["id"],)).fetchone()
            if not active: active=db.execute("SELECT 1 FROM bills WHERE owner_id=? AND merchant_wallet=? AND status NOT IN ('settled','refunded') LIMIT 1",(user["id"],current)).fetchone()
            if active: raise ApiError(409,"You cannot change the linked wallet while a payment or bill is active.")
        db.execute("UPDATE wallet_challenges SET used_at=? WHERE id=? AND used_at IS NULL",(now(),challenge_id))
        db.execute("UPDATE users SET wallet_address=? WHERE id=?",(address,user["id"]))
        db.execute("UPDATE bills SET merchant_wallet=? WHERE owner_id=? AND merchant_wallet IS NULL AND requests_created_at IS NULL",(address,user["id"]))
        updated=db.execute("SELECT * FROM users WHERE id=?",(user["id"],)).fetchone()
        self.send_json(200,{"user":self.user_payload(updated),"verified":True})

    def wallet_challenge(self,db,user):
        data=self.body(); address=clean_text(data.get("address"),"Wallet address",64)
        try:
            if len(decode_base58(address)) != 32: raise ValueError("public key length")
        except Exception as exc:
            raise ApiError(400,"Invalid Solana wallet address.") from exc
        occupied=db.execute("SELECT id FROM users WHERE wallet_address=? AND id<>?",(address,user["id"])).fetchone()
        if occupied: raise ApiError(409,"This wallet is linked to another AllSet account.")
        challenge_id=str(uuid.uuid4()); issued=now(); nonce=secrets.token_urlsafe(24)
        message=("AllSet wallet ownership verification\n"
                 f"Account: {user['id']}\nWallet: {address}\nNonce: {nonce}\nTime: {issued}\n"
                 "This signature only proves wallet ownership; it does not initiate a token transfer.")
        db.execute("DELETE FROM wallet_challenges WHERE expires_at<? OR used_at IS NOT NULL",(issued-600,))
        db.execute("INSERT INTO wallet_challenges(id,user_id,wallet_address,message,expires_at) VALUES(?,?,?,?,?)",
                   (challenge_id,user["id"],address,message,issued+300))
        self.send_json(201,{"challengeId":challenge_id,"message":message,"expiresAt":issued+300})

    def unlink_wallet(self,db,user):
        pending=db.execute("""SELECT 1 FROM payment_requests pr JOIN bills b ON b.id=pr.bill_id
            WHERE pr.user_id=? AND pr.status IN ('pending','paid') AND b.status NOT IN ('settled','refunded') LIMIT 1""",(user["id"],)).fetchone()
        if not pending: pending=db.execute("SELECT 1 FROM bills WHERE owner_id=? AND merchant_wallet=? AND status NOT IN ('settled','refunded') LIMIT 1",(user["id"],user["wallet_address"])).fetchone()
        if pending: raise ApiError(409,"You cannot unlink your wallet while a payment request is still active.")
        db.execute("UPDATE users SET wallet_address=NULL WHERE id=?",(user["id"],))
        self.send_json(200,{"unlinked":True})

    def _chain(self):
        try:
            import solana_chain
            return solana_chain
        except ImportError as exc:
            raise ApiError(503,"Solana components are missing. Run allset-backend/start.command.") from exc

    def _sync_chain_state(self,db,bill,state):
        if state is None: return
        paid_minor=state["paidAmount"]//10_000
        refunded_minor=sum(p["amount"] for p in state["participants"] if p["refunded"])//10_000
        for allocation in state["participants"]:
            person=db.execute("SELECT id FROM users WHERE wallet_address=?",(allocation["wallet"],)).fetchone()
            if not person: continue
            status="refunded" if allocation["refunded"] else ("paid" if allocation["paid"] else "pending")
            db.execute("UPDATE bill_participants SET status=? WHERE bill_id=? AND user_id=?",(status,bill["id"],person["id"]))
            db.execute("UPDATE payment_requests SET status=? WHERE bill_id=? AND user_id=?",(status,bill["id"],person["id"]))
        chain_status=state["status"]
        db.execute("UPDATE bills SET chain_status=?,chain_paid_minor=?,chain_refunded_minor=?,status=CASE WHEN ? IN ('settled','refunding','refunded','funded') THEN ? ELSE status END,settled_at=CASE WHEN ?='settled' THEN COALESCE(settled_at,?) ELSE settled_at END WHERE id=?",
                   (chain_status,paid_minor,refunded_minor,chain_status,chain_status,chain_status,now(),bill["id"]))

    def escrow_action(self,db,user,bid,action,method):
        bill=self.bill_for_user(db,user,bid)
        chain=self._chain()
        bill_digest=chain.bill_hash(bid)
        escrow_address=bill["escrow_address"] or str(chain.escrow_pda(bill_digest))
        if method=="GET":
            try: state=chain.read_escrow(escrow_address,bill_digest)
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            self._sync_chain_state(db,bill,state)
            refreshed=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
            self.send_json(200,{"escrow":state,"bill":self.bill_payload(db,bid),"programId":str(chain.program_id()),"mint":str(chain.usdc_mint())})
            return

        if action=="initialize":
            if not bill["requests_created_at"]: raise ApiError(409,"Select participants and create their shares first.")
            if user["id"]!=bill["session_owner_id"]: raise ApiError(403,"Only the person who started the split can create the escrow.")
            wallet=user["wallet_address"]
            if not wallet: raise ApiError(409,"Connect your Phantom wallet before starting the escrow.")
            if not bill["merchant_wallet"]: raise ApiError(409,"The business account owner must connect a wallet and then recreate the bill.")
            rows=db.execute("SELECT p.amount_minor,u.wallet_address FROM bill_participants p JOIN users u ON u.id=p.user_id WHERE p.bill_id=? ORDER BY p.rowid",(bid,)).fetchall()
            if any(not row["wallet_address"] for row in rows): raise ApiError(409,"Every participant must connect a Phantom wallet.")
            if any(row["amount_minor"]<=0 for row in rows): raise ApiError(409,"Each participant’s share must be greater than zero.")
            allocations=[(row["wallet_address"],row["amount_minor"]*10_000) for row in rows]
            try:
                transaction,escrow_address=chain.prepare_initialize(wallet,bill["merchant_wallet"],bill_digest,bill["total_minor"]*10_000,bill["expires_at"],allocations)
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            db.execute("UPDATE bills SET escrow_address=?,chain_status='initializing' WHERE id=?",(escrow_address,bid))
            self.send_json(200,{"transaction":transaction,"escrowAddress":escrow_address,"kind":"initialize_escrow","amountMinor":bill["total_minor"]})
            return

        if action in ("deposit","refund"):
            if not bill["requests_created_at"]: raise ApiError(409,"Payment requests for this bill have not been created yet.")
            if not user["wallet_address"]: raise ApiError(409,"Connect your Phantom wallet before paying.")
            if not db.execute("SELECT 1 FROM bill_participants WHERE bill_id=? AND user_id=?",(bid,user["id"])).fetchone():
                raise ApiError(403,"You do not have a payment share for this bill.")
            try: state=chain.read_escrow(escrow_address,bill_digest)
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            if state is None: raise ApiError(409,"The escrow has not been created yet. The person who started the split must initialize it.")
            if action=="deposit":
                allocation=next((p for p in state["participants"] if p["wallet"]==user["wallet_address"]),None)
                if allocation is None: raise ApiError(403,"This wallet is not on the bill’s participant list.")
                if allocation["paid"]: raise ApiError(409,"This payment has already completed on-chain.")
                if state["status"]!="open" or now()>state["deadline"]: raise ApiError(409,"The payment period has expired or the escrow is closed.")
                try: transaction=chain.prepare_deposit(user["wallet_address"],bill_digest,allocation["amount"],chain.Pubkey.from_string(escrow_address))
                except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
                self.send_json(200,{"transaction":transaction,"escrowAddress":escrow_address,"kind":"deposit","amountMinor":allocation["amount"]//10_000,"expiresAt":state["deadline"]})
                return
            if now()<state["deadline"] or state["status"] not in ("open","refunding"):
                raise ApiError(409,"A refund can only be started after the payment period expires with an unpaid balance.")
            allocation=next((p for p in state["participants"] if p["wallet"]==user["wallet_address"]),None)
            if allocation is None or not allocation["paid"]: raise ApiError(409,"You do not have a completed payment to refund.")
            if allocation["refunded"]: raise ApiError(409,"This payment has already been refunded.")
            try: transaction=chain.prepare_refund(user["wallet_address"],bill_digest,chain.Pubkey.from_string(escrow_address))
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            self.send_json(200,{"transaction":transaction,"escrowAddress":escrow_address,"kind":"refund","amountMinor":allocation["amount"]//10_000})
            return

        if action=="settle":
            if user["id"]!=bill["owner_id"] or not bill["merchant_wallet"] or user["wallet_address"]!=bill["merchant_wallet"]:
                raise ApiError(403,"Only the account linked to the business wallet can transfer funds to the business.")
            try: state=chain.read_escrow(escrow_address,bill_digest)
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            if state is None or state["status"]!="funded": raise ApiError(409,"Funds cannot be transferred to the business until all participants have paid.")
            try: transaction=chain.prepare_settle(user["wallet_address"],bill["merchant_wallet"],bill_digest,chain.Pubkey.from_string(escrow_address))
            except chain.ChainError as exc: raise ApiError(502,str(exc)) from exc
            self.send_json(200,{"transaction":transaction,"escrowAddress":escrow_address,"kind":"settle","amountMinor":bill["total_minor"]})
            return

        if action=="confirm":
            data=self.body(); kind=clean_text(data.get("kind"),"Transaction type",40)
            signature=clean_text(data.get("signature"),"Transaction signature",100)
            expected_action={"initialize_escrow":"initialize_escrow","deposit":"deposit","settle":"settle","refund":"refund"}.get(kind)
            if not expected_action: raise ApiError(400,"Invalid transaction type.")
            if not user["wallet_address"]: raise ApiError(409,"The wallet that signed this transaction is no longer linked to the account.")
            if kind=="initialize_escrow" and user["id"]!=bill["session_owner_id"]:
                raise ApiError(403,"You did not start this payment session.")
            if kind=="settle" and user["id"]!=bill["owner_id"]:
                raise ApiError(403,"Only the account that created this business bill can close it.")
            if kind in ("deposit","refund") and not db.execute("SELECT 1 FROM bill_participants WHERE bill_id=? AND user_id=?",(bid,user["id"])).fetchone():
                raise ApiError(403,"You do not have a payment share for this bill.")
            try:
                chain.verify_program_transaction(signature,expected_action,bill_digest,user["wallet_address"],escrow_address)
                state=chain.read_escrow(escrow_address,bill_digest)
            except chain.ChainError as exc: raise ApiError(409,str(exc)) from exc
            if state is None: raise ApiError(409,"The transaction was confirmed, but the escrow account cannot be read yet.")
            if kind=="initialize_escrow":
                if state["creator"]!=user["wallet_address"] or state["merchant"]!=bill["merchant_wallet"] or state["totalAmount"]!=bill["total_minor"]*10_000:
                    raise ApiError(409,"The on-chain escrow does not match this bill’s business and amount.")
                expected={row["wallet_address"]:row["amount_minor"]*10_000 for row in db.execute("SELECT p.amount_minor,u.wallet_address FROM bill_participants p JOIN users u ON u.id=p.user_id WHERE p.bill_id=?",(bid,)).fetchall()}
                actual={p["wallet"]:p["amount"] for p in state["participants"]}
                if expected!=actual: raise ApiError(409,"On-chain payment shares do not match the shares in the app.")
                db.execute("UPDATE bills SET escrow_address=?,escrow_init_signature=?,chain_status=? WHERE id=?",(escrow_address,signature,state["status"],bid))
            elif kind=="deposit":
                allocation=next((p for p in state["participants"] if p["wallet"]==user["wallet_address"]),None)
                expected=db.execute("SELECT amount_minor FROM bill_participants WHERE bill_id=? AND user_id=?",(bid,user["id"])).fetchone()
                if not allocation or not allocation["paid"] or not expected or allocation["amount"]!=expected["amount_minor"]*10_000:
                    raise ApiError(409,"The on-chain transaction did not pay the expected share for this user.")
                existing=db.execute("SELECT id FROM payments WHERE bill_id=? AND user_id=? AND status='confirmed'",(bid,user["id"])).fetchone()
                if not existing:
                    db.execute("INSERT OR IGNORE INTO payments(id,bill_id,user_id,amount_minor,tx_signature,status,created_at) VALUES(?,?,?,?,?,'confirmed',?)",
                               (str(uuid.uuid4()),bid,user["id"],expected["amount_minor"],signature,now()))
            elif kind=="refund":
                allocation=next((p for p in state["participants"] if p["wallet"]==user["wallet_address"]),None)
                payment=db.execute("SELECT id FROM payments WHERE bill_id=? AND user_id=? AND status='confirmed' ORDER BY created_at DESC LIMIT 1",(bid,user["id"])).fetchone()
                if not allocation or not allocation["refunded"] or not payment:
                    raise ApiError(409,"The refund could not be verified on-chain. No matching prior payment was found.")
                db.execute("INSERT OR IGNORE INTO refunds(id,payment_id,tx_signature,status,created_at) VALUES(?,?,?,'confirmed',?)",
                           (str(uuid.uuid4()),payment["id"],signature,now()))
            elif kind=="settle" and state["status"]!="settled":
                raise ApiError(409,"The transfer to the business has not completed on-chain yet.")
            self._sync_chain_state(db,bill,state)
            if kind=="settle": db.execute("UPDATE bills SET status='settled',settled_at=COALESCE(settled_at,?) WHERE id=?",(now(),bid))
            self.send_json(200,{"verified":True,"signature":signature,"escrow":state,"bill":self.bill_payload(db,bid)})
            return

        raise ApiError(404,"Payment transaction not found.")


if __name__ == "__main__":
    initialize()
    print(f"AllSet API ready: http://{HOST}:{PORT}  (database: {DB_PATH})")
    try:
        ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
    except KeyboardInterrupt:
        print("AllSet API stopped.")
