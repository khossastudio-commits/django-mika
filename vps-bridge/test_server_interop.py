#!/usr/bin/env python3
"""Testes do servidor para os tipos interop: validação, confirmação
obrigatória em smarthome.action, idempotência e TTL.

Correr:  python3 -m unittest test_server_interop -v
"""

import json
import secrets
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import interop
import server as bridge

KEY = secrets.token_urlsafe(48)


def action_payload(key="idem-0001", now=None):
    now = int(now or time.time())
    expires = now + 600
    scope = interop.smarthome_scope("pc-casa", "lock.porta", "lock", {},
                                    key, expires)
    conf = interop.make_confirmation(scope, KEY, "mika-ui", "conf-0001", now=now)
    return {"entity_id": "lock.porta", "action": "lock", "params": {},
            "confirmation": conf}


class ServerInteropTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.token = secrets.token_urlsafe(48)
        cls.tmp = tempfile.TemporaryDirectory()
        cls.httpd = bridge.make_server(
            "127.0.0.1", 0, cls.token,
            str(Path(cls.tmp.name) / "test.db"), max_body=65536)
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.tmp.cleanup()

    def call(self, method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", data=data, method=method)
        req.add_header("Content-Type", "application/json")
        req.add_header("Authorization", f"Bearer {self.token}")
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read() or b"{}")

    def test_state_livre_forca_sem_confirmacao(self):
        s, body = self.call("POST", "/v1/tasks", {
            "target_device": "pc-casa", "created_by": "telemovel",
            "kind": "smarthome.state",
            "payload": {"entity_id": "light.sala"},
            "requires_confirmation": True,  # leitura: servidor força False
            "idempotency_key": "state-0001", "ttl_seconds": 120})
        self.assertEqual(s, 201)
        s, task = self.call("GET", f"/v1/tasks/{body['task_id']}")
        self.assertFalse(task["requires_confirmation"])
        self.assertEqual(task["idempotency_key"], "state-0001")
        self.assertIsNotNone(task["expires_at"])

    def test_action_sem_confirmacao_recusada_na_ponte(self):
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "pc-casa", "created_by": "telemovel",
            "kind": "smarthome.action",
            "payload": {"entity_id": "lock.porta", "action": "lock"},
            "idempotency_key": "act-00001"})
        self.assertEqual(s, 400)

    def test_action_confirmada_e_idempotencia(self):
        request = {
            "target_device": "pc-casa", "created_by": "telemovel",
            "kind": "smarthome.action", "payload": action_payload("act-00002"),
            "requires_confirmation": False,  # servidor força True
            "idempotency_key": "act-00002", "ttl_seconds": 300}
        s, body = self.call("POST", "/v1/tasks", request)
        self.assertEqual(s, 201)
        task_id = body["task_id"]
        s, task = self.call("GET", f"/v1/tasks/{task_id}")
        self.assertTrue(task["requires_confirmation"])
        # Repetir o mesmo pedido: mesma tarefa, deduplicated.
        s, again = self.call("POST", "/v1/tasks", request)
        self.assertEqual(s, 200)
        self.assertTrue(again["deduplicated"])
        self.assertEqual(again["task_id"], task_id)
        # Mesma chave, pedido diferente: conflito.
        other = {**request, "payload": action_payload("act-00002")}
        other["payload"] = {**other["payload"], "action": "unlock"}
        s, _ = self.call("POST", "/v1/tasks", other)
        self.assertEqual(s, 409)

    def test_django_message_e_confirmacao_sem_assinatura(self):
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "telemovel", "created_by": "django",
            "kind": "django.message",
            "payload": {"type": "report", "message_id": "msg-00001",
                        "subject": "Estado", "body": "OK"},
            "idempotency_key": "msg-00001"})
        self.assertEqual(s, 201)
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "telemovel", "created_by": "django",
            "kind": "django.message",
            "payload": {"type": "confirmation", "message_id": "msg-00002",
                        "subject": "Aprovado", "body": "Sim",
                        "decision": "approved", "subject_id": "pedido-01"},
            "idempotency_key": "msg-00002"})
        self.assertEqual(s, 400)  # sem confirmation assinada não entra

    def test_ttl_expirado_nunca_entregue(self):
        s, body = self.call("POST", "/v1/tasks", {
            "target_device": "pc-ttl", "created_by": "telemovel",
            "kind": "smarthome.state",
            "payload": {"entity_id": "light.sala"},
            "idempotency_key": "ttl-00001", "ttl_seconds": 30})
        self.assertEqual(s, 201)
        # Forçar expiração na base (simula o tempo passar).
        store = self.httpd.store
        with store.lock, store.conn:
            store.conn.execute(
                "UPDATE tasks SET expires_at = ? WHERE task_id = ?",
                (int(time.time()) - 1, body["task_id"]))
        s, pending = self.call("GET", "/v1/tasks/pending?device_id=pc-ttl")
        self.assertNotIn(body["task_id"],
                         [t["task_id"] for t in pending["tasks"]])
        s, result = self.call("GET", f"/v1/tasks/{body['task_id']}/result")
        self.assertEqual(result["status"], "expired")

    def test_validacao_idempotencia_e_ttl(self):
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "pc-casa", "kind": "ping",
            "idempotency_key": "curta"})
        self.assertEqual(s, 400)
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "pc-casa", "kind": "ping", "ttl_seconds": 5})
        self.assertEqual(s, 400)


if __name__ == "__main__":
    unittest.main()
