"""Small, local task relay for the Duet Android prototype."""

import argparse
from contextlib import closing
import hashlib
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import sqlite3
from uuid import UUID


SCHEMA = """
CREATE TABLE IF NOT EXISTS invitations (
    digest TEXT PRIMARY KEY,
    pair_id TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('sender', 'receiver'))
);
CREATE TABLE IF NOT EXISTS tasks (
    position INTEGER PRIMARY KEY,
    pair_id TEXT NOT NULL,
    id TEXT NOT NULL,
    title TEXT NOT NULL,
    note TEXT NOT NULL,
    done INTEGER NOT NULL DEFAULT 0,
    UNIQUE (pair_id, id)
);
"""
MAX_TASKS = 150
MAX_BODY = 8192


class Problem(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


def connect(path):
    db = sqlite3.connect(path, timeout=5)
    db.row_factory = sqlite3.Row
    return db


def initialize(path):
    with closing(connect(path)) as db:
        db.execute("PRAGMA journal_mode=WAL")
        db.executescript(SCHEMA)


def digest(code):
    return hashlib.sha256(code.encode("ascii")).hexdigest()


def create_pair(path):
    pair_id = secrets.token_hex(16)
    sender = "s_" + secrets.token_urlsafe(24)
    receiver = "r_" + secrets.token_urlsafe(24)
    with closing(connect(path)) as db, db:
        db.executemany("INSERT INTO invitations VALUES (?, ?, ?)", [
            (digest(sender), pair_id, "sender"), (digest(receiver), pair_id, "receiver"),
        ])
    return sender, receiver


def task_id(value):
    try:
        if isinstance(value, str) and str(UUID(value)) == value:
            return value
    except ValueError:
        pass
    raise Problem(HTTPStatus.BAD_REQUEST, "Invalid task id")


def task_text(value, max_length):
    if not isinstance(value, str) or "\x00" in value or len(value) > max_length:
        raise Problem(HTTPStatus.BAD_REQUEST, "Invalid text")
    return value.strip()


def store_task(db, pair, body):
    key = task_id(body.get("id"))
    title = task_text(body.get("title"), 100)
    note = task_text(body.get("note"), 400)
    if not title:
        raise Problem(HTTPStatus.BAD_REQUEST, "Title required")
    older = db.execute(
        "SELECT title, note FROM tasks WHERE pair_id=? AND id=?", (pair, key)
    ).fetchone()
    if older is not None:
        if tuple(older) != (title, note):
            raise Problem(HTTPStatus.CONFLICT, "Task id already used")
        return
    total = db.execute("SELECT COUNT(*) FROM tasks WHERE pair_id=?", (pair,)).fetchone()[0]
    if total >= MAX_TASKS:
        raise Problem(HTTPStatus.CONFLICT, "Pair task limit reached")
    db.execute(
        "INSERT INTO tasks(pair_id,id,title,note) VALUES(?,?,?,?)", (pair, key, title, note)
    )


def complete_task(db, pair, body):
    key = task_id(body.get("id"))
    done = body.get("done")
    if type(done) is not bool:
        raise Problem(HTTPStatus.BAD_REQUEST, "Boolean status required")
    result = db.execute("UPDATE tasks SET done=? WHERE pair_id=? AND id=?", (done, pair, key))
    if result.rowcount != 1:
        raise Problem(HTTPStatus.NOT_FOUND, "Task not found")


def task_list(db, pair):
    rows = db.execute(
        "SELECT id, title, note, done FROM tasks WHERE pair_id=? ORDER BY position DESC", (pair,)
    )
    return {"tasks": [dict(row, done=bool(row["done"])) for row in rows]}


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(8)

    def log_message(self, _format, *_args):
        pass

    def send_json(self, status, payload):
        encoded = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def body_json(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            raise Problem(HTTPStatus.BAD_REQUEST, "Invalid content length") from None
        if not 0 < length <= MAX_BODY:
            raise Problem(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "Invalid request size")
        try:
            data = json.loads(self.rfile.read(length))
        except (ValueError, RecursionError):
            raise Problem(HTTPStatus.BAD_REQUEST, "Invalid JSON") from None
        if not isinstance(data, dict):
            raise Problem(HTTPStatus.BAD_REQUEST, "JSON object required")
        return data

    def handle_tasks(self, method):
        try:
            if self.path not in ("/tasks", "/complete") or (method == "GET" and self.path != "/tasks"):
                raise Problem(HTTPStatus.NOT_FOUND, "Not found")
            prefix, _, code = self.headers.get("Authorization", "").partition(" ")
            if prefix != "Bearer" or len(code) != 34 or not code.isascii():
                raise Problem(HTTPStatus.UNAUTHORIZED, "Invalid invitation")
            with closing(connect(self.server.database)) as db, db:
                invitation = db.execute("SELECT pair_id, role FROM invitations WHERE digest=?",
                                        (digest(code),)).fetchone()
                if invitation is None:
                    raise Problem(HTTPStatus.UNAUTHORIZED, "Invalid invitation")
                pair, role = invitation
                if method == "POST":
                    required = "sender" if self.path == "/tasks" else "receiver"
                    if role != required:
                        raise Problem(HTTPStatus.FORBIDDEN, "Role cannot perform this action")
                    body = self.body_json()
                    db.execute("BEGIN IMMEDIATE")
                    if self.path == "/tasks":
                        store_task(db, pair, body)
                    else:
                        complete_task(db, pair, body)
                result = task_list(db, pair)
            self.send_json(HTTPStatus.OK, result)
        except Problem as error:
            self.send_json(error.status, {"error": str(error)})
        except sqlite3.Error:
            self.send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "Storage temporarily unavailable"})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass

    def do_GET(self):
        self.handle_tasks("GET")

    def do_POST(self):
        self.handle_tasks("POST")


def serve(path, bind, port):
    with ThreadingHTTPServer((bind, port), Handler) as server:
        server.database = path
        print(f"Duet relay: http://{bind}:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, default=Path(__file__).with_name("duet.sqlite"))
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("pair", help="create two private invitation codes")
    run = commands.add_parser("serve", help="start the relay")
    run.add_argument("--bind", default="127.0.0.1")
    run.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    initialize(args.db)
    if args.command == "pair":
        sender, receiver = create_pair(args.db)
        print(f"Sender:   {sender}\nReceiver: {receiver}")
    else:
        serve(args.db, args.bind, args.port)


if __name__ == "__main__":
    main()
