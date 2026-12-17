#!/usr/bin/env python3
"""Mika VPS Bridge — ponte sempre ligada entre o telemóvel (Mika) e computadores.

Servidor de referência em Python 3, apenas biblioteca padrão (sem pip):
corre em qualquer VPS básica. Guarda uma fila de tarefas/resultados e a
presença (heartbeat) dos dispositivos em SQLite.

Autenticação: um único token partilhado, gerado pelo dono e fornecido fora
do código — variável de ambiente VPS_BRIDGE_TOKEN ou ficheiro indicado por
VPS_BRIDGE_TOKEN_FILE (permissões 600). Nunca há segredos neste ficheiro.
Comparação do token em tempo constante (hmac.compare_digest).

TLS: por omissão escuta só em 127.0.0.1 e deve ficar atrás de um reverse
proxy com TLS (Caddy — ver README.md). Em alternativa, VPS_BRIDGE_TLS_CERT
+ VPS_BRIDGE_TLS_KEY ligam TLS directamente neste processo. Nunca exponha
este servidor em HTTP simples para a Internet: o token viajaria em claro.

Tipos conhecidos (interop.py, ao lado deste ficheiro): smarthome.list e
smarthome.state são leitura livre; smarthome.action exige confirmação do
dono assinada no payload (a bridge valida forma/prazos, o nó verifica a
assinatura — a bridge não tem a chave); django.message transporta
mensagens tipadas Mika<->django. Sem interop.py, esses tipos são recusados
(fail-closed) e o resto da fila continua a funcionar.

Endpoints (JSON; todos /v1/* exigem "Authorization: Bearer <token>"):
  GET  /health                          -> {"ok": true} (sem auth, sem dados)
  POST /v1/heartbeat                    {device_id, name?, kind?, meta?}
  GET  /v1/devices                      -> dispositivos + online/last_seen
  POST /v1/tasks                        {target_device, kind, payload?,
                                         created_by?, requires_confirmation?,
                                         idempotency_key?, ttl_seconds?}
                                        -> 201 {task_id, status: "pending"}
                                        (repetir idempotency_key com o mesmo
                                        pedido devolve a tarefa existente com
                                        deduplicated: true; com pedido
                                        diferente, 409)
  GET  /v1/tasks/pending?device_id=X    -> tarefas pendentes para X
       (&claim=1 marca-as "delivered" ao entregar)
  GET  /v1/tasks/<id>                   -> tarefa completa (inclui resultado)
  POST /v1/tasks/<id>/result            {device_id, status, result?}
                                        status: done | failed | rejected
  GET  /v1/tasks/<id>/result            -> {task_id, status, result, ...}

Configuração por variáveis de ambiente:
  VPS_BRIDGE_TOKEN       token (ou VPS_BRIDGE_TOKEN_FILE)
  VPS_BRIDGE_HOST        omissão 127.0.0.1
  VPS_BRIDGE_PORT        omissão 8787
  VPS_BRIDGE_DB          omissão ./vps-bridge.db (ao lado deste ficheiro)
  VPS_BRIDGE_MAX_BODY    bytes máximos por pedido (omissão 262144)
  VPS_BRIDGE_TASK_TTL_DAYS  apagar tarefas concluídas após N dias (omissão 7)
  VPS_BRIDGE_TLS_CERT / VPS_BRIDGE_TLS_KEY   TLS directo (opcional)

Logs: método, caminho (sem query), estado HTTP. Nunca o token nem corpos.
"""

from __future__ import annotations

import hmac
import json
import os
import re
import sqlite3
import ssl
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

try:
    import interop
except ImportError:  # deploy antigo só com server.py: tipos novos recusados
    interop = None  # type: ignore[assignment]

ONLINE_WINDOW_SECONDS = 120
ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
KIND_RE = re.compile(r"^[a-z][a-z0-9_.-]{0,63}$")
RESULT_STATUSES = {"done", "failed", "rejected"}


def _env_int(name: str, default: int) -> int:
    try:
        return int(os.environ.get(name, "") or default)
    except ValueError:
        return default


def load_token() -> str:
    token = os.environ.get("VPS_BRIDGE_TOKEN", "").strip()
    if not token:
        token_file = os.environ.get("VPS_BRIDGE_TOKEN_FILE", "").strip()
        if token_file:
            token = Path(token_file).read_text(encoding="utf-8").strip()
    if len(token) < 32:
        raise SystemExit(
            "Token em falta ou demasiado curto: defina VPS_BRIDGE_TOKEN ou "
            "VPS_BRIDGE_TOKEN_FILE com um token de pelo menos 32 caracteres "
            "(gere um com: python3 -c \"import secrets; print(secrets.token_urlsafe(48))\")"
        )
    return token


class Store:
    """SQLite com um lock global: simples e suficiente para uma ponte pessoal."""

    def __init__(self, db_path: str, task_ttl_days: int = 7):
        self.lock = threading.Lock()
        self.task_ttl_seconds = max(1, task_ttl_days) * 86400
        self.conn = sqlite3.connect(db_path, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        with self.lock, self.conn:
            self.conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS devices (
                    device_id TEXT PRIMARY KEY,
                    name TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL DEFAULT '',
                    meta TEXT NOT NULL DEFAULT '{}',
                    first_seen INTEGER NOT NULL,
                    last_seen INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS tasks (
                    task_id TEXT PRIMARY KEY,
                    target_device TEXT NOT NULL,
                    created_by TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL,
                    payload TEXT NOT NULL DEFAULT '{}',
                    requires_confirmation INTEGER NOT NULL DEFAULT 1,
                    status TEXT NOT NULL DEFAULT 'pending',
                    result TEXT,
                    created_at INTEGER NOT NULL,
                    delivered_at INTEGER,
                    finished_at INTEGER,
                    idempotency_key TEXT,
                    expires_at INTEGER
                );
                CREATE INDEX IF NOT EXISTS idx_tasks_target_status
                    ON tasks (target_device, status, created_at);
                """
            )
            # Migração de bases criadas antes da idempotência/TTL.
            cols = {r[1] for r in self.conn.execute("PRAGMA table_info(tasks)")}
            if "idempotency_key" not in cols:
                self.conn.execute("ALTER TABLE tasks ADD COLUMN idempotency_key TEXT")
            if "expires_at" not in cols:
                self.conn.execute("ALTER TABLE tasks ADD COLUMN expires_at INTEGER")
            self.conn.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_tasks_idempotency"
                " ON tasks (created_by, idempotency_key)"
                " WHERE idempotency_key IS NOT NULL")

    # -- dispositivos -----------------------------------------------------
    def heartbeat(self, device_id: str, name: str, kind: str, meta: dict) -> None:
        now = int(time.time())
        with self.lock, self.conn:
            self.conn.execute(
                """
                INSERT INTO devices (device_id, name, kind, meta, first_seen, last_seen)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(device_id) DO UPDATE SET
                    name = excluded.name, kind = excluded.kind,
                    meta = excluded.meta, last_seen = excluded.last_seen
                """,
                (device_id, name, kind, json.dumps(meta), now, now),
            )

    def devices(self) -> list[dict]:
        now = int(time.time())
        with self.lock:
            rows = self.conn.execute(
                "SELECT * FROM devices ORDER BY last_seen DESC"
            ).fetchall()
        return [
            {
                "device_id": r["device_id"],
                "name": r["name"],
                "kind": r["kind"],
                "meta": json.loads(r["meta"]),
                "first_seen": r["first_seen"],
                "last_seen": r["last_seen"],
                "online": now - r["last_seen"] <= ONLINE_WINDOW_SECONDS,
            }
            for r in rows
        ]

    # -- tarefas ----------------------------------------------------------
    def create_task(self, target: str, created_by: str, kind: str,
                    payload: dict, requires_confirmation: bool,
                    idempotency_key: str | None = None,
                    ttl_seconds: int | None = None) -> tuple[str, bool] | None:
        """Devolve (task_id, deduplicated), ou None se a chave de
        idempotência já existe com um pedido DIFERENTE (conflito)."""
        now = int(time.time())
        expires_at = now + ttl_seconds if ttl_seconds else None
        with self.lock, self.conn:
            if idempotency_key:
                row = self.conn.execute(
                    "SELECT * FROM tasks WHERE created_by = ?"
                    " AND idempotency_key = ?",
                    (created_by, idempotency_key)).fetchone()
                if row is not None:
                    same = (row["target_device"] == target
                            and row["kind"] == kind
                            and json.loads(row["payload"]) == payload)
                    return (row["task_id"], True) if same else None
            task_id = uuid.uuid4().hex
            self.conn.execute(
                "INSERT INTO tasks (task_id, target_device, created_by, kind,"
                " payload, requires_confirmation, created_at,"
                " idempotency_key, expires_at)"
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (task_id, target, created_by, kind, json.dumps(payload),
                 1 if requires_confirmation else 0, now,
                 idempotency_key, expires_at),
            )
            self._cleanup_locked(now)
        return task_id, False

    def pending(self, device_id: str, claim: bool) -> list[dict]:
        now = int(time.time())
        with self.lock, self.conn:
            # Pedidos com TTL vencido nunca são entregues: uma acção de
            # casa inteligente pedida há uma hora não executa agora.
            self.conn.execute(
                "UPDATE tasks SET status = 'expired', finished_at = ?"
                " WHERE status = 'pending' AND expires_at IS NOT NULL"
                " AND expires_at <= ?", (now, now))
            rows = self.conn.execute(
                "SELECT * FROM tasks WHERE target_device = ? AND status = 'pending'"
                " ORDER BY created_at ASC LIMIT 50",
                (device_id,),
            ).fetchall()
            if claim and rows:
                self.conn.executemany(
                    "UPDATE tasks SET status = 'delivered', delivered_at = ?"
                    " WHERE task_id = ?",
                    [(now, r["task_id"]) for r in rows],
                )
        return [self._task_dict(r, delivered=claim) for r in rows]

    def get_task(self, task_id: str) -> dict | None:
        with self.lock:
            row = self.conn.execute(
                "SELECT * FROM tasks WHERE task_id = ?", (task_id,)
            ).fetchone()
        return self._task_dict(row) if row else None

    def post_result(self, task_id: str, device_id: str, status: str,
                    result) -> str:
        """Devolve 'ok', 'not_found', 'wrong_device' ou 'already_finished'."""
        now = int(time.time())
        with self.lock, self.conn:
            row = self.conn.execute(
                "SELECT target_device, status FROM tasks WHERE task_id = ?",
                (task_id,),
            ).fetchone()
            if row is None:
                return "not_found"
            if row["target_device"] != device_id:
                return "wrong_device"
            if row["status"] in RESULT_STATUSES or row["status"] == "expired":
                return "already_finished"
            self.conn.execute(
                "UPDATE tasks SET status = ?, result = ?, finished_at = ?"
                " WHERE task_id = ?",
                (status, json.dumps(result), now, task_id),
            )
        return "ok"

    def _cleanup_locked(self, now: int) -> None:
        self.conn.execute(
            "DELETE FROM tasks WHERE finished_at IS NOT NULL AND finished_at < ?",
            (now - self.task_ttl_seconds,),
        )

    @staticmethod
    def _task_dict(row: sqlite3.Row, delivered: bool = False) -> dict:
        return {
            "task_id": row["task_id"],
            "target_device": row["target_device"],
            "created_by": row["created_by"],
            "kind": row["kind"],
            "payload": json.loads(row["payload"]),
            "requires_confirmation": bool(row["requires_confirmation"]),
            "status": "delivered" if delivered else row["status"],
            "result": json.loads(row["result"]) if row["result"] else None,
            "created_at": row["created_at"],
            "idempotency_key": row["idempotency_key"],
            "expires_at": row["expires_at"],
            "delivered_at": row["delivered_at"],
            "finished_at": row["finished_at"],
        }


class BridgeHandler(BaseHTTPRequestHandler):
    server_version = "MikaVpsBridge/1.0"
    protocol_version = "HTTP/1.1"

    # -- infra ------------------------------------------------------------
    @property
    def store(self) -> Store:
        return self.server.store  # type: ignore[attr-defined]

    def log_message(self, fmt, *args):  # sem query strings, sem cabeçalhos
        path = urlparse(self.path).path
        sys.stderr.write("%s %s %s\n" % (self.command, path, args[1] if len(args) > 1 else ""))

    def _send_json(self, code: int, obj: dict) -> None:
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _error(self, code: int, message: str) -> None:
        self._send_json(code, {"error": message})

    def _authorized(self) -> bool:
        header = self.headers.get("Authorization", "")
        presented = header[7:] if header.startswith("Bearer ") else ""
        expected = self.server.token  # type: ignore[attr-defined]
        return bool(presented) and hmac.compare_digest(presented, expected)

    def _read_json(self) -> dict | None:
        length = self.headers.get("Content-Length")
        if length is None:
            return {}
        try:
            size = int(length)
        except ValueError:
            self._error(400, "invalid Content-Length")
            return None
        if size < 0 or size > self.server.max_body:  # type: ignore[attr-defined]
            self._error(413, "body too large")
            return None
        raw = self.rfile.read(size) if size else b""
        if not raw:
            return {}
        try:
            data = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            self._error(400, "body must be JSON")
            return None
        if not isinstance(data, dict):
            self._error(400, "body must be a JSON object")
            return None
        return data

    # -- validação ----------------------------------------------------------
    @staticmethod
    def _valid_id(value) -> bool:
        return isinstance(value, str) and bool(ID_RE.match(value))

    # -- rotas --------------------------------------------------------------
    def do_GET(self):
        parsed = urlparse(self.path)
        path, query = parsed.path, parse_qs(parsed.query)
        if path == "/health":
            return self._send_json(200, {"ok": True})
        if not self._authorized():
            return self._error(401, "unauthorized")
        if path == "/v1/devices":
            return self._send_json(200, {"devices": self.store.devices()})
        if path == "/v1/tasks/pending":
            device_id = (query.get("device_id") or [""])[0]
            if not self._valid_id(device_id):
                return self._error(400, "device_id inválido")
            claim = (query.get("claim") or ["0"])[0] in ("1", "true")
            return self._send_json(
                200, {"tasks": self.store.pending(device_id, claim)})
        m = re.match(r"^/v1/tasks/([0-9a-f]{32})(/result)?$", path)
        if m:
            task = self.store.get_task(m.group(1))
            if task is None:
                return self._error(404, "tarefa não encontrada")
            if m.group(2):
                return self._send_json(200, {
                    "task_id": task["task_id"], "status": task["status"],
                    "result": task["result"],
                    "finished_at": task["finished_at"],
                })
            return self._send_json(200, task)
        return self._error(404, "rota não encontrada")

    def do_POST(self):
        path = urlparse(self.path).path
        if not self._authorized():
            return self._error(401, "unauthorized")
        body = self._read_json()
        if body is None:
            return
        if path == "/v1/heartbeat":
            device_id = body.get("device_id")
            if not self._valid_id(device_id):
                return self._error(400, "device_id inválido")
            name = str(body.get("name") or "")[:80]
            kind = str(body.get("kind") or "")[:32]
            meta = body.get("meta") if isinstance(body.get("meta"), dict) else {}
            self.store.heartbeat(device_id, name, kind, meta)
            return self._send_json(200, {"ok": True, "server_time": int(time.time())})
        if path == "/v1/tasks":
            target, kind = body.get("target_device"), body.get("kind")
            if not self._valid_id(target):
                return self._error(400, "target_device inválido")
            if not isinstance(kind, str) or not KIND_RE.match(kind):
                return self._error(400, "kind inválido (ex.: ping, open_url)")
            payload = body.get("payload") if isinstance(body.get("payload"), dict) else {}
            created_by = body.get("created_by") or ""
            if created_by and not self._valid_id(created_by):
                return self._error(400, "created_by inválido")
            # Por omissão exige confirmação no dispositivo que executa:
            # quem cria a tarefa só a dispensa explicitamente.
            requires = body.get("requires_confirmation", True) is not False
            if kind.startswith(("smarthome.", "django.")):
                if interop is None:
                    return self._error(400, "interop.py em falta no servidor")
                err, forced = interop.validate_task(kind, payload)
                if err:
                    return self._error(400, err)
                if forced is not None:
                    requires = forced
            idempotency_key = body.get("idempotency_key")
            if idempotency_key is not None and not (
                    isinstance(idempotency_key, str)
                    and interop is not None
                    and interop.IDEMPOTENCY_RE.match(idempotency_key)):
                return self._error(400, "idempotency_key inválida")
            ttl = body.get("ttl_seconds")
            if ttl is not None and not (isinstance(ttl, int)
                                        and not isinstance(ttl, bool)
                                        and 30 <= ttl <= 86400):
                return self._error(400, "ttl_seconds entre 30 e 86400")
            created = self.store.create_task(
                target, created_by, kind, payload, requires,
                idempotency_key=idempotency_key, ttl_seconds=ttl)
            if created is None:
                return self._error(
                    409, "idempotency_key já usada com outro pedido")
            task_id, deduplicated = created
            return self._send_json(200 if deduplicated else 201, {
                "task_id": task_id, "status": "pending",
                "deduplicated": deduplicated})
        m = re.match(r"^/v1/tasks/([0-9a-f]{32})/result$", path)
        if m:
            device_id, status = body.get("device_id"), body.get("status")
            if not self._valid_id(device_id):
                return self._error(400, "device_id inválido")
            if status not in RESULT_STATUSES:
                return self._error(400, "status deve ser done, failed ou rejected")
            outcome = self.store.post_result(
                m.group(1), device_id, status, body.get("result"))
            if outcome == "not_found":
                return self._error(404, "tarefa não encontrada")
            if outcome == "wrong_device":
                return self._error(403, "esta tarefa é de outro dispositivo")
            if outcome == "already_finished":
                return self._error(409, "tarefa já concluída")
            return self._send_json(200, {"ok": True, "status": status})
        return self._error(404, "rota não encontrada")


def make_server(host: str, port: int, token: str, db_path: str,
                max_body: int = 262144, task_ttl_days: int = 7) -> ThreadingHTTPServer:
    httpd = ThreadingHTTPServer((host, port), BridgeHandler)
    httpd.daemon_threads = True
    httpd.store = Store(db_path, task_ttl_days)  # type: ignore[attr-defined]
    httpd.token = token  # type: ignore[attr-defined]
    httpd.max_body = max_body  # type: ignore[attr-defined]
    return httpd


def main() -> None:
    token = load_token()
    host = os.environ.get("VPS_BRIDGE_HOST", "127.0.0.1")
    port = _env_int("VPS_BRIDGE_PORT", 8787)
    db_path = os.environ.get(
        "VPS_BRIDGE_DB", str(Path(__file__).with_name("vps-bridge.db")))
    httpd = make_server(host, port, token, db_path,
                        max_body=_env_int("VPS_BRIDGE_MAX_BODY", 262144),
                        task_ttl_days=_env_int("VPS_BRIDGE_TASK_TTL_DAYS", 7))
    cert, key = os.environ.get("VPS_BRIDGE_TLS_CERT"), os.environ.get("VPS_BRIDGE_TLS_KEY")
    scheme = "http"
    if cert and key:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(cert, key)
        httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
        scheme = "https"
    elif host not in ("127.0.0.1", "localhost", "::1"):
        sys.stderr.write(
            "AVISO: a escutar fora de localhost sem TLS. Ponha um reverse "
            "proxy com TLS (Caddy) à frente ou defina VPS_BRIDGE_TLS_CERT/KEY.\n")
    sys.stderr.write(f"Mika VPS Bridge em {scheme}://{host}:{port} (db: {db_path})\n")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
