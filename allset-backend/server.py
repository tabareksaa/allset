#!/usr/bin/env python3
"""AllSet's persistent local API. Uses only Python's standard library."""
from __future__ import annotations

import hashlib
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


def initialize() -> None:
    with connect() as db:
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
        CREATE TABLE IF NOT EXISTS bills (
            id TEXT PRIMARY KEY, public_code TEXT NOT NULL UNIQUE,
            merchant_name TEXT NOT NULL, merchant_location TEXT NOT NULL DEFAULT '',
            merchant_wallet TEXT, table_label TEXT NOT NULL DEFAULT '', currency TEXT NOT NULL DEFAULT 'TRY',
            status TEXT NOT NULL DEFAULT 'open', split_mode TEXT,
            total_minor INTEGER NOT NULL, owner_id TEXT NOT NULL REFERENCES users(id),
            session_owner_id TEXT REFERENCES users(id),
            created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
            requests_created_at INTEGER, settled_at INTEGER, closed_at INTEGER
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
        CREATE INDEX IF NOT EXISTS idx_bill_owner ON bills(owner_id, created_at DESC);
        CREATE INDEX IF NOT EXISTS idx_group_member_user ON group_members(user_id);
        CREATE INDEX IF NOT EXISTS idx_requests_user ON payment_requests(user_id, status);
        """)


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        self.status, self.message = status, message


def clean_text(value: object, field: str, limit: int, *, required: bool = True) -> str:
    if not isinstance(value, str):
        raise ApiError(400, f"{field} alanı metin olmalı.")
    value = value.strip()
    if required and not value:
        raise ApiError(400, f"{field} boş bırakılamaz.")
    if len(value) > limit:
        raise ApiError(400, f"{field} en fazla {limit} karakter olabilir.")
    return value


def row_dict(row: sqlite3.Row | None):
    return dict(row) if row is not None else None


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
            raise ApiError(413, "İstek çok büyük.")
        try:
            value = json.loads(self.rfile.read(length) or b"{}")
        except (json.JSONDecodeError, UnicodeDecodeError):
            raise ApiError(400, "Geçersiz JSON.")
        if not isinstance(value, dict):
            raise ApiError(400, "İstek gövdesi JSON nesnesi olmalı.")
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
            with connect() as db:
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
                    match = re.fullmatch(r"/api/groups/([^/]+)/members", path)
                    if match and method == "POST": return self.add_group_member(db, user, match.group(1))
                    if match and method == "DELETE": return self.remove_group_member(db, user, match.group(1))
                    if path == "/api/bills" and method == "GET": return self.list_bills(db, user)
                    if path == "/api/bills" and method == "POST": return self.create_bill(db, user)
                    match = re.fullmatch(r"/api/bills/([^/]+)/split", path)
                    if match and method == "POST": return self.create_split(db, user, match.group(1))
                    match = re.fullmatch(r"/api/bills/([^/]+)", path)
                    if match and method == "GET": return self.bill_detail(db, user, match.group(1))
                    match = re.fullmatch(r"/api/payments/requests", path)
                    if match and method == "GET": return self.my_requests(db, user)
                    if path == "/api/wallet" and method == "POST": return self.link_wallet(db, user)
                    raise ApiError(404, "Bu adres bulunamadı.")
                if path.startswith("/public/bills/") and method == "GET":
                    return self.public_bill(db, path.removeprefix("/public/bills/"))
                raise ApiError(404, "Bu adres bulunamadı.")
        except ApiError as e:
            self.send_json(e.status, {"error": e.message})
        except sqlite3.IntegrityError as e:
            message = "Bu kayıt zaten mevcut ya da verilen bilgiler geçersiz."
            if "users.email" in str(e): message = "Bu e-posta ile hesap zaten var."
            self.send_json(409, {"error": message})
        except Exception as e:
            print("API error:", repr(e))
            self.send_json(500, {"error": "Sunucu hatası oluştu."})

    def require_user(self, db):
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            raise ApiError(401, "Devam etmek için giriş yap.")
        token_hash = hashlib.sha256(auth[7:].encode()).hexdigest()
        row = db.execute("SELECT u.* FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token_hash=? AND s.expires_at>?", (token_hash, now())).fetchone()
        if not row: raise ApiError(401, "Oturumun sona ermiş. Yeniden giriş yap.")
        return row

    def issue_session(self, db, user_id: str):
        token = secrets.token_urlsafe(40)
        db.execute("INSERT INTO sessions(token_hash,user_id,expires_at) VALUES(?,?,?)", (hashlib.sha256(token.encode()).hexdigest(), user_id, now()+TOKEN_TTL))
        return token

    def user_payload(self, user):
        return {"id": user["id"], "name": user["name"], "email": user["email"], "walletAddress": user["wallet_address"]}

    def register(self, db):
        data = self.body()
        name = clean_text(data.get("name"), "Ad", 60)
        email = clean_text(data.get("email"), "E-posta", 254).lower()
        password = data.get("password")
        if not re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+", email): raise ApiError(400, "Geçerli bir e-posta yaz.")
        if not isinstance(password, str) or len(password) < 10: raise ApiError(400, "Şifre en az 10 karakter olmalı.")
        uid, salt = str(uuid.uuid4()), secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 240_000).hex()
        db.execute("INSERT INTO users(id,name,email,password_salt,password_hash,created_at) VALUES(?,?,?,?,?,?)", (uid,name,email,salt.hex(),digest,now()))
        group_id = str(uuid.uuid4())
        db.execute("INSERT INTO groups(id,name,owner_id,created_at) VALUES(?,?,?,?)", (group_id,"Arkadaşlarım",uid,now()))
        db.execute("INSERT INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)", (group_id,uid,now()))
        user = db.execute("SELECT * FROM users WHERE id=?",(uid,)).fetchone()
        self.send_json(201,{"token":self.issue_session(db,uid),"user":self.user_payload(user),"defaultGroupId":group_id})

    def login(self, db):
        data=self.body(); email=clean_text(data.get("email"),"E-posta",254).lower(); password=data.get("password")
        row=db.execute("SELECT * FROM users WHERE email=?",(email,)).fetchone()
        if not row or not isinstance(password,str) or hashlib.pbkdf2_hmac("sha256",password.encode(),bytes.fromhex(row["password_salt"]),240_000).hex()!=row["password_hash"]:
            raise ApiError(401,"E-posta veya şifre hatalı.")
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
        name=clean_text(self.body().get("name"),"Grup adı",60); gid=str(uuid.uuid4())
        db.execute("INSERT INTO groups(id,name,owner_id,created_at) VALUES(?,?,?,?)",(gid,name,user["id"],now()))
        db.execute("INSERT INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)",(gid,user["id"],now()))
        self.send_json(201,{"group":{"id":gid,"name":name,"ownerId":user["id"],"memberCount":1,"members":[self.user_payload(user)]}})

    def group_owner(self,db,user,gid):
        g=db.execute("SELECT * FROM groups WHERE id=?",(gid,)).fetchone()
        if not g: raise ApiError(404,"Grup bulunamadı.")
        if g["owner_id"]!=user["id"]: raise ApiError(403,"Bu grubu yalnızca oluşturan kişi düzenleyebilir.")
        return g

    def add_group_member(self,db,user,gid):
        self.group_owner(db,user,gid); email=clean_text(self.body().get("email"),"E-posta",254).lower()
        target=db.execute("SELECT id,name,email,wallet_address FROM users WHERE email=?",(email,)).fetchone()
        if not target: raise ApiError(404,"Bu e-posta ile kayıtlı hesap bulunamadı.")
        db.execute("INSERT OR IGNORE INTO group_members(group_id,user_id,joined_at) VALUES(?,?,?)",(gid,target["id"],now()))
        self.send_json(200,{"member":self.user_payload(target)})

    def remove_group_member(self,db,user,gid):
        self.group_owner(db,user,gid); target_id=self.body().get("userId")
        if target_id==user["id"]: raise ApiError(400,"Grup sahibi kendisini çıkaramaz.")
        db.execute("DELETE FROM group_members WHERE group_id=? AND user_id=?",(gid,target_id)); self.send_json(200,{"removed":True})

    def create_bill(self,db,user):
        data=self.body(); merchant=clean_text(data.get("merchantName"),"İşletme adı",100)
        location=clean_text(data.get("merchantLocation", ""),"Konum",120,required=False)
        table=clean_text(data.get("tableLabel", ""),"Masa",40,required=False)
        wallet=clean_text(data.get("merchantWallet", ""),"İşletme cüzdanı",64,required=False) or None
        items=data.get("items")
        if not isinstance(items,list) or not items or len(items)>100: raise ApiError(400,"Adisyona 1–100 ürün ekle.")
        total=0; normalized=[]
        for item in items:
            if not isinstance(item,dict): raise ApiError(400,"Ürün bilgisi geçersiz.")
            title=clean_text(item.get("name"),"Ürün adı",100)
            qty=item.get("quantity"); price=item.get("unitPriceMinor")
            if not isinstance(qty,int) or qty<1 or qty>500 or not isinstance(price,int) or price<0 or price>100_000_000:
                raise ApiError(400,"Ürün adedi veya kuruş cinsinden fiyat geçersiz.")
            total+=qty*price; normalized.append((str(uuid.uuid4()),title,qty,price))
        if total<=0 or total>2_000_000_000: raise ApiError(400,"Adisyon toplamı geçersiz.")
        bid=str(uuid.uuid4()); code=secrets.token_urlsafe(12).replace("-","").replace("_","")[:16].upper()
        expiry=data.get("expiresInMinutes",30)
        if not isinstance(expiry,int) or not 5<=expiry<=240: raise ApiError(400,"Ödeme süresi 5–240 dakika olmalı.")
        db.execute("INSERT INTO bills(id,public_code,merchant_name,merchant_location,merchant_wallet,table_label,total_minor,owner_id,created_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?)",(bid,code,merchant,location,wallet,table,total,user["id"],now(),now()+expiry*60))
        for iid,title,qty,price in normalized: db.execute("INSERT INTO bill_items(id,bill_id,name,quantity,unit_price_minor) VALUES(?,?,?,?,?)",(iid,bid,title,qty,price))
        self.send_json(201,{"bill":self.bill_payload(db,bid),"qrPayload":f"allset://bill/{code}"})

    def bill_payload(self,db,bid):
        bill=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not bill: return None
        items=db.execute("SELECT id,name,quantity,unit_price_minor FROM bill_items WHERE bill_id=? ORDER BY rowid",(bid,)).fetchall()
        participants=db.execute("""SELECT p.user_id,p.amount_minor,p.status,u.name,u.email FROM bill_participants p JOIN users u ON u.id=p.user_id WHERE p.bill_id=?""",(bid,)).fetchall()
        assignments=db.execute("SELECT item_id,unit_index,user_id FROM item_assignments WHERE item_id IN (SELECT id FROM bill_items WHERE bill_id=?)",(bid,)).fetchall()
        paid=db.execute("SELECT COALESCE(SUM(amount_minor),0) n FROM payments WHERE bill_id=? AND status='confirmed'",(bid,)).fetchone()["n"]
        return {"id":bill["id"],"code":bill["public_code"],"merchantName":bill["merchant_name"],"merchantLocation":bill["merchant_location"],"merchantWallet":bill["merchant_wallet"],"tableLabel":bill["table_label"],"currency":bill["currency"],"status":bill["status"],"splitMode":bill["split_mode"],"totalMinor":bill["total_minor"],"paidMinor":paid,"remainingMinor":max(0,bill["total_minor"]-paid),"createdAt":bill["created_at"],"expiresAt":bill["expires_at"],"requestsCreated":bool(bill["requests_created_at"]),"items":[{"id":i["id"],"name":i["name"],"quantity":i["quantity"],"unitPriceMinor":i["unit_price_minor"]} for i in items],"participants":[{"userId":p["user_id"],"name":p["name"],"email":p["email"],"amountMinor":p["amount_minor"],"status":p["status"]} for p in participants],"assignments":[{"itemId":a["item_id"],"unitIndex":a["unit_index"],"userId":a["user_id"]} for a in assignments]}

    def list_bills(self,db,user):
        rows=db.execute("SELECT id FROM bills WHERE owner_id=? ORDER BY created_at DESC LIMIT 100",(user["id"],)).fetchall()
        self.send_json(200,{"bills":[self.bill_payload(db,r["id"]) for r in rows]})

    def bill_for_user(self,db,user,bid):
        b=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not b: raise ApiError(404,"Adisyon bulunamadı.")
        participant=db.execute("SELECT 1 FROM bill_participants WHERE bill_id=? AND user_id=?",(bid,user["id"])).fetchone()
        if b["owner_id"]!=user["id"] and not participant: raise ApiError(403,"Bu adisyonu görüntüleme iznin yok.")
        return b

    def bill_detail(self,db,user,bid):
        self.bill_for_user(db,user,bid); self.send_json(200,{"bill":self.bill_payload(db,bid)})

    def public_bill(self,db,code):
        row=db.execute("SELECT id FROM bills WHERE public_code=?",(code.upper(),)).fetchone()
        if not row: raise ApiError(404,"Bu QR kodla eşleşen adisyon yok.")
        bill=self.bill_payload(db,row["id"])
        bill.pop("participants",None); bill.pop("assignments",None)
        self.send_json(200,{"bill":bill})

    def create_split(self,db,user,bid):
        data=self.body(); bill=db.execute("SELECT * FROM bills WHERE id=?",(bid,)).fetchone()
        if not bill: raise ApiError(404,"Adisyon bulunamadı.")
        if bill["status"]!="open" or bill["requests_created_at"]: raise ApiError(409,"Bu adisyonun ödeme talepleri kilitlenmiş.")
        if bill["session_owner_id"] not in (None,user["id"]): raise ApiError(409,"Bu adisyon için başka biri ödeme oturumu başlatmış.")
        mode=data.get("mode"); participant_ids=data.get("participantIds")
        if mode not in ("equal","items") or not isinstance(participant_ids,list) or not participant_ids or len(set(participant_ids))!=len(participant_ids): raise ApiError(400,"Bölüştürme biçimi veya katılımcılar geçersiz.")
        if len(participant_ids)>40: raise ApiError(400,"En fazla 40 kişi seçilebilir.")
        placeholders=",".join("?" for _ in participant_ids)
        valid=db.execute(f"SELECT user_id FROM group_members WHERE user_id IN ({placeholders})",participant_ids).fetchall()
        valid_ids={r["user_id"] for r in valid}
        if valid_ids!=set(participant_ids): raise ApiError(400,"Katılımcılardan biri kayıtlı kullanıcı değil.")
        group_check=db.execute("SELECT a.group_id FROM group_members a JOIN group_members b ON a.group_id=b.group_id WHERE a.user_id=? AND b.user_id IN ("+placeholders+") GROUP BY a.group_id HAVING COUNT(DISTINCT b.user_id)=? LIMIT 1",(user["id"],*participant_ids,len(participant_ids))).fetchone()
        if not group_check: raise ApiError(400,"Seçilen herkes aynı arkadaş grubunda olmalı.")
        items=db.execute("SELECT * FROM bill_items WHERE bill_id=? ORDER BY rowid",(bid,)).fetchall()
        assignments=data.get("assignments",[]); shares={uid:0 for uid in participant_ids}
        db.execute("BEGIN IMMEDIATE")
        try:
            current=db.execute("SELECT requests_created_at,session_owner_id,status FROM bills WHERE id=?",(bid,)).fetchone()
            if current["status"]!="open" or current["requests_created_at"] or current["session_owner_id"] not in (None,user["id"]):
                raise ApiError(409,"Bu adisyon için başka biri ödeme oturumu başlatmış.")
            db.execute("DELETE FROM item_assignments WHERE item_id IN (SELECT id FROM bill_items WHERE bill_id=?)",(bid,))
            if mode=="equal":
                base,remainder=divmod(bill["total_minor"],len(participant_ids))
                for index,uid in enumerate(participant_ids): shares[uid]=base+(1 if index<remainder else 0)
            else:
                if not isinstance(assignments,list): raise ApiError(400,"Ürün atamaları geçersiz.")
                by_key={}
                for a in assignments:
                    if not isinstance(a,dict): raise ApiError(400,"Ürün ataması geçersiz.")
                    key=(a.get("itemId"),a.get("unitIndex"))
                    if key in by_key: raise ApiError(400,"Aynı ürün adedini iki kez atayamazsın.")
                    by_key[key]=a.get("userId")
                for item in items:
                    for unit in range(item["quantity"]):
                        owner=by_key.get((item["id"],unit))
                        if owner not in shares: raise ApiError(400,"Her ürün adedini seçilmiş bir kişiye ata.")
                        shares[owner]+=item["unit_price_minor"]
                        db.execute("INSERT INTO item_assignments(item_id,unit_index,user_id) VALUES(?,?,?)",(item["id"],unit,owner))
                if sum(shares.values())!=bill["total_minor"]: raise ApiError(400,"Kişi paylarının toplamı adisyonla eşleşmiyor.")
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
        self.send_json(200,{"requests":[{"id":r["request_id"],"amountMinor":r["amount_minor"],"status":r["request_status"],"createdAt":r["created_at"],"billId":r["id"],"billCode":r["public_code"],"merchantName":r["merchant_name"],"billTotalMinor":r["total_minor"],"expiresAt":r["expires_at"],"billStatus":r["bill_status"]} for r in rows]})

    def link_wallet(self,db,user):
        data=self.body(); address=clean_text(data.get("address"),"Cüzdan adresi",64)
        # Ownership proof must be a wallet signature verified by a chain-aware client/server.
        # Saving an arbitrary address would let another user impersonate its owner.
        raise ApiError(501,"Cüzdan bağlamak için imzalı Phantom doğrulaması henüz yapılandırılmadı.")


if __name__ == "__main__":
    initialize()
    print(f"AllSet API hazır: http://{HOST}:{PORT}  (veritabanı: {DB_PATH})")
    try:
        ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
    except KeyboardInterrupt:
        print("AllSet API kapatıldı.")
