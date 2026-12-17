#!/usr/bin/env python3
"""Testes do servidor da ponte (unittest da biblioteca padrão).

Correr:  python3 -m unittest test_server -v     (nesta pasta)
Usa um token de teste gerado em memória e uma base de dados temporária;
nada aqui é um segredo real.
"""

import json
import secrets
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

import server as bridge


class BridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.token = secrets.token_urlsafe(48)
        cls.tmp = tempfile.TemporaryDirectory()
        cls.httpd = bridge.make_server(
            "127.0.0.1", 0, cls.token,
            str(Path(cls.tmp.name) / "test.db"), max_body=4096)
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.tmp.cleanup()

    def call(self, method, path, body=None, token="__default__"):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}", data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if token == "__default__":
            token = self.token
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read() or b"{}")

    def test_health_sem_auth(self):
        status, body = self.call("GET", "/health", token=None)
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])

    def test_sem_token_e_token_errado(self):
        self.assertEqual(self.call("GET", "/v1/devices", token=None)[0], 401)
        self.assertEqual(self.call("GET", "/v1/devices", token="x" * 48)[0], 401)

    def test_fluxo_completo(self):
        # Presença dos dois lados.
        s, _ = self.call("POST", "/v1/heartbeat",
                         {"device_id": "telemovel", "name": "Mika", "kind": "android"})
        self.assertEqual(s, 200)
        s, _ = self.call("POST", "/v1/heartbeat",
                         {"device_id": "pc-casa", "name": "PC", "kind": "computer"})
        self.assertEqual(s, 200)
        s, body = self.call("GET", "/v1/devices")
        ids = {d["device_id"]: d for d in body["devices"]}
        self.assertTrue(ids["telemovel"]["online"])
        self.assertTrue(ids["pc-casa"]["online"])

        # PC cria tarefa para o telemóvel; confirmação exigida por omissão.
        s, body = self.call("POST", "/v1/tasks", {
            "target_device": "telemovel", "created_by": "pc-casa",
            "kind": "ping", "payload": {"msg": "olá"}})
        self.assertEqual(s, 201)
        task_id = body["task_id"]

        # Telemóvel vê a pendente (e só ele).
        s, body = self.call("GET", "/v1/tasks/pending?device_id=telemovel")
        mine = [t for t in body["tasks"] if t["task_id"] == task_id]
        self.assertEqual(len(mine), 1)
        self.assertTrue(mine[0]["requires_confirmation"])
        self.assertEqual(mine[0]["payload"]["msg"], "olá")
        s, body = self.call("GET", "/v1/tasks/pending?device_id=pc-casa")
        self.assertNotIn(task_id, [t["task_id"] for t in body["tasks"]])

        # Outro dispositivo não pode responder por ele.
        s, _ = self.call("POST", f"/v1/tasks/{task_id}/result",
                         {"device_id": "pc-casa", "status": "done"})
        self.assertEqual(s, 403)

        # Telemóvel responde; PC lê o resultado.
        s, _ = self.call("POST", f"/v1/tasks/{task_id}/result",
                         {"device_id": "telemovel", "status": "done",
                          "result": {"pong": True}})
        self.assertEqual(s, 200)
        s, body = self.call("GET", f"/v1/tasks/{task_id}/result")
        self.assertEqual(body["status"], "done")
        self.assertEqual(body["result"], {"pong": True})

        # Segunda resposta é recusada; já não está pendente.
        s, _ = self.call("POST", f"/v1/tasks/{task_id}/result",
                         {"device_id": "telemovel", "status": "done"})
        self.assertEqual(s, 409)
        s, body = self.call("GET", "/v1/tasks/pending?device_id=telemovel")
        self.assertNotIn(task_id, [t["task_id"] for t in body["tasks"]])

    def test_claim_marca_entregue(self):
        _, body = self.call("POST", "/v1/tasks", {
            "target_device": "pc-casa", "kind": "echo",
            "requires_confirmation": False})
        task_id = body["task_id"]
        s, body = self.call("GET", "/v1/tasks/pending?device_id=pc-casa&claim=1")
        claimed = [t for t in body["tasks"] if t["task_id"] == task_id]
        self.assertEqual(claimed[0]["status"], "delivered")
        self.assertFalse(claimed[0]["requires_confirmation"])
        s, body = self.call("GET", "/v1/tasks/pending?device_id=pc-casa")
        self.assertNotIn(task_id, [t["task_id"] for t in body["tasks"]])

    def test_validacao_e_limites(self):
        self.assertEqual(self.call("POST", "/v1/heartbeat",
                                   {"device_id": "mau id!"})[0], 400)
        self.assertEqual(self.call("POST", "/v1/tasks",
                                   {"target_device": "telemovel",
                                    "kind": "MAU KIND"})[0], 400)
        self.assertEqual(self.call("GET", "/v1/tasks/" + "0" * 32)[0], 404)
        s, _ = self.call("POST", "/v1/tasks", {
            "target_device": "telemovel", "kind": "ping",
            "payload": {"grande": "x" * 5000}})
        self.assertEqual(s, 413)


if __name__ == "__main__":
    unittest.main()
