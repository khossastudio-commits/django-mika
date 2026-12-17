#!/usr/bin/env python3
"""Testes do protocolo interop + executor do nó + cliente django.

Correr:  python3 -m unittest test_interop test_server_interop -v
Home Assistant e bridge são falsos (opener injectado): nenhum teste toca
na rede nem em dispositivos reais. Chaves são geradas em memória.
"""

import json
import secrets
import tempfile
import unittest
from pathlib import Path

import interop
from django_client import DjangoBridgeClient
from smarthome_executor import SmartHomeExecutor, validate_ha_url

NOW = 1_800_000_000
KEY = secrets.token_urlsafe(48)


def signed_action_payload(entity="lock.porta", action="lock", params=None,
                          key="idem-0001", target="pc-casa", now=NOW,
                          signing_key=KEY):
    params = params or {}
    expires = now + 600
    scope = interop.smarthome_scope(target, entity, action, params, key, expires)
    conf = interop.make_confirmation(scope, signing_key, "mika-ui",
                                     "conf-0001", now=now)
    return {"entity_id": entity, "action": action, "params": params,
            "confirmation": conf}


class FakeHA:
    def __init__(self):
        self.states = {
            "lock.porta": {"entity_id": "lock.porta", "state": "unlocked",
                           "attributes": {"friendly_name": "Porta"}},
            "light.sala": {"entity_id": "light.sala", "state": "off",
                           "attributes": {"friendly_name": "Sala"}},
            "person.dono": {"entity_id": "person.dono", "state": "home",
                            "attributes": {}},
        }
        self.calls = []

    def __call__(self, method, url, headers, body):
        self.calls.append((method, url, json.loads(body) if body else None))
        assert headers["Authorization"].startswith("Bearer ")
        if method == "GET" and url.endswith("/api/states"):
            return 200, list(self.states.values())
        if method == "GET" and "/api/states/" in url:
            entity = url.rsplit("/", 1)[1]
            return (200, self.states[entity]) if entity in self.states else (404, None)
        if method == "POST" and "/api/services/" in url:
            data = json.loads(body)
            entity, service = data["entity_id"], url.rsplit("/", 1)[1]
            new_state = {"lock": "locked", "unlock": "unlocked",
                         "turn_on": "on", "turn_off": "off"}[service]
            self.states[entity]["state"] = new_state
            return 200, []
        return 500, None


def make_executor(ha, tmp, key=KEY):
    return SmartHomeExecutor(
        ha_url="http://homeassistant.local:8123", ha_token="ha-test-token",
        confirmation_key=key, device_id="pc-casa",
        ledger_path=str(Path(tmp) / "ledger.json"), opener=ha,
        now_fn=lambda: NOW)


class ValidateTaskTest(unittest.TestCase):
    def test_state_livre_e_action_exige_confirmacao(self):
        err, forced = interop.validate_task(
            "smarthome.state", {"entity_id": "light.sala"})
        self.assertIsNone(err)
        self.assertFalse(forced)
        err, _ = interop.validate_task(
            "smarthome.action", {"entity_id": "lock.porta", "action": "lock"})
        self.assertIn("confirmação", err)
        err, forced = interop.validate_task(
            "smarthome.action", signed_action_payload())
        self.assertIsNone(err)
        self.assertTrue(forced)

    def test_accao_e_params_fora_da_allowlist(self):
        payload = signed_action_payload(action="run_shell")
        self.assertIsNotNone(interop.validate_task("smarthome.action", payload)[0])
        payload = signed_action_payload(params={"brightness": 1.5})
        self.assertIsNotNone(interop.validate_task("smarthome.action", payload)[0])

    def test_django_message_tipos(self):
        ok = {"type": "report", "message_id": "msg-00001",
              "subject": "Estado", "body": "Tudo bem."}
        self.assertIsNone(interop.validate_task("django.message", ok)[0])
        bad = {**ok, "type": "ordem"}
        self.assertIsNotNone(interop.validate_task("django.message", bad)[0])
        conf = {**ok, "type": "confirmation", "decision": "approved",
                "subject_id": "pedido-01"}
        self.assertIsNotNone(interop.validate_task("django.message", conf)[0])


class ConfirmationTest(unittest.TestCase):
    def test_scope_liga_ao_pedido_exacta(self):
        payload = signed_action_payload()
        conf = payload["confirmation"]
        scope_ok = interop.smarthome_scope(
            "pc-casa", "lock.porta", "lock", {}, "idem-0001", conf["expires_at"])
        self.assertIsNone(interop.verify_confirmation(conf, scope_ok, KEY, now=NOW))
        # Reutilizar para destrancar, outro nó ou outra chave de idempotência falha.
        for scope in (
            interop.smarthome_scope("pc-casa", "lock.porta", "unlock", {},
                                    "idem-0001", conf["expires_at"]),
            interop.smarthome_scope("pc-outro", "lock.porta", "lock", {},
                                    "idem-0001", conf["expires_at"]),
            interop.smarthome_scope("pc-casa", "lock.porta", "lock", {},
                                    "idem-9999", conf["expires_at"]),
        ):
            self.assertIsNotNone(
                interop.verify_confirmation(conf, scope, KEY, now=NOW))
        self.assertIsNotNone(
            interop.verify_confirmation(conf, scope_ok, "x" * 40, now=NOW))
        self.assertIsNotNone(interop.verify_confirmation(
            conf, scope_ok, KEY, now=conf["expires_at"] + 1))
        self.assertIsNotNone(interop.verify_confirmation(conf, scope_ok, "", now=NOW))


class ExecutorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.ha = FakeHA()
        self.executor = make_executor(self.ha, self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def task(self, kind, payload, key="idem-0001"):
        return {"task_id": "t" * 32, "kind": kind, "payload": payload,
                "idempotency_key": key, "target_device": "pc-casa"}

    def test_list_e_state_livres_sem_dominios_privados(self):
        status, result = self.executor.execute(self.task("smarthome.list", {}))
        self.assertEqual(status, "done")
        ids = [e["entity_id"] for e in result["entities"]]
        self.assertIn("lock.porta", ids)
        self.assertNotIn("person.dono", ids)
        status, result = self.executor.execute(
            self.task("smarthome.state", {"entity_id": "person.dono"}))
        self.assertEqual(status, "failed")  # domínio não exposto

    def test_action_sem_confirmacao_valida_nao_toca_no_ha(self):
        payload = signed_action_payload(signing_key=secrets.token_urlsafe(48))
        status, result = self.executor.execute(
            self.task("smarthome.action", payload))
        self.assertEqual(status, "rejected")
        self.assertFalse(result["executed"])
        self.assertEqual(self.ha.calls, [])
        self.assertEqual(self.ha.states["lock.porta"]["state"], "unlocked")

    def test_action_confirmada_executa_verifica_e_deduplica(self):
        task = self.task("smarthome.action", signed_action_payload())
        status, result = self.executor.execute(task)
        self.assertEqual(status, "done")
        self.assertTrue(result["executed"])
        self.assertTrue(result["verified"])
        self.assertEqual(result["state_before"]["state"], "unlocked")
        self.assertEqual(result["state_after"]["state"], "locked")
        calls_after_first = len(self.ha.calls)
        # Replay com a mesma chave: resultado guardado, zero chamadas novas.
        status, replay = self.executor.execute(task)
        self.assertEqual(status, "done")
        self.assertTrue(replay["deduplicated"])
        self.assertEqual(len(self.ha.calls), calls_after_first)

    def test_action_params_e_dominio_validados_no_no(self):
        payload = signed_action_payload(entity="light.sala", action="lock")
        status, _ = self.executor.execute(self.task("smarthome.action", payload))
        self.assertEqual(status, "rejected")
        payload = signed_action_payload(entity="light.sala", action="turn_on",
                                        params={"brightness": 999})
        status, _ = self.executor.execute(self.task("smarthome.action", payload))
        self.assertEqual(status, "rejected")
        self.assertEqual(self.ha.calls, [])

    def test_tipo_desconhecido_recusado(self):
        status, _ = self.executor.execute(self.task("shell.exec", {"cmd": "id"}))
        self.assertEqual(status, "rejected")
        self.assertEqual(self.ha.calls, [])

    def test_ha_url_publica_http_recusada(self):
        with self.assertRaises(ValueError):
            validate_ha_url("http://203.0.113.10:8123")
        self.assertTrue(validate_ha_url("http://100.87.17.111:8123"))
        self.assertTrue(validate_ha_url("https://ha.exemplo.com"))


class DjangoClientTest(unittest.TestCase):
    def test_confirmacao_assinada_e_verificada(self):
        sent = {}

        def opener(method, url, headers, body):
            sent["body"] = json.loads(body)
            return 201, {"task_id": "a" * 32, "status": "pending"}

        client = DjangoBridgeClient(
            "https://ponte.exemplo.com", "token-de-teste", confirmation_key=KEY,
            opener=opener, now_fn=lambda: NOW)
        client.send_confirmation("pedido-01", "approved", "Aprovado",
                                 "O dono aprovou no cartão.")
        payload = sent["body"]["payload"]
        self.assertEqual(sent["body"]["kind"], "django.message")
        # O Mika (alvo telemovel) verifica com a mesma chave.
        scope = interop.django_confirmation_scope(
            "telemovel", "pedido-01", "approved", payload["message_id"],
            payload["confirmation"]["expires_at"])
        self.assertIsNone(interop.verify_confirmation(
            payload["confirmation"], scope, KEY, now=NOW))
        # Adulterar a decisão invalida.
        scope_bad = interop.django_confirmation_scope(
            "telemovel", "pedido-01", "denied", payload["message_id"],
            payload["confirmation"]["expires_at"])
        self.assertIsNotNone(interop.verify_confirmation(
            payload["confirmation"], scope_bad, KEY, now=NOW))

    def test_send_message_idempotente_e_validado(self):
        bodies = []

        def opener(method, url, headers, body):
            bodies.append(json.loads(body))
            return 201, {"task_id": "b" * 32}

        client = DjangoBridgeClient("https://ponte.exemplo.com", "t",
                                    opener=opener, now_fn=lambda: NOW)
        client.send_message_id("msg-00001", "followup", "Verificar", "Detalhe")
        self.assertEqual(bodies[0]["idempotency_key"], "msg-00001")
        with self.assertRaises(ValueError):
            client.send_message("ordem", "x", "y")


if __name__ == "__main__":
    unittest.main()
