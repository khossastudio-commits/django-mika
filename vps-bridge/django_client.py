#!/usr/bin/env python3
"""Cliente de referência do lado django para o canal Mika <-> django.

O django (assistente do dono, fora do telemóvel) e o Mika (no telemóvel)
falam através da VPS bridge: cada um anuncia presença (heartbeat), deixa
mensagens tipadas na fila do outro e recolhe as suas. Sem servidor novo,
sem portas abertas: os dois ligam para fora, para a bridge.

Mensagens (kind django.message):
  request       pedido de trabalho/informação ao outro lado
  report        relatório de estado/resultado
  question      pergunta que espera resposta (reply_to na resposta)
  confirmation  decisão do dono (approved/denied) sobre um subject_id,
                assinada com a chave de confirmação — só se emite DEPOIS
                de o dono aprovar de facto (cartão de aprovação); quem
                recebe verifica a assinatura e nunca auto-aprova nada
  followup      assunto pendente para verificar mais tarde

Configuração por ambiente (nunca ponha segredos no código):
  VPS_BRIDGE_URL          https://ponte.exemplo.com
  VPS_BRIDGE_TOKEN        token da bridge (o mesmo dos outros lados)
  DJANGO_DEVICE_ID        omissão: django
  MIKA_DEVICE_ID          omissão: telemovel
  MIKA_CONFIRMATION_KEY   chave de confirmação do dono (>=32 caracteres);
                          só necessária para emitir/verificar confirmações

Uso:
  python3 django_client.py heartbeat
  python3 django_client.py devices
  python3 django_client.py send report "Backup" "Terminou às 03:00."
  python3 django_client.py poll            # mensagens para o django
  python3 django_client.py poll --ack      # idem, confirmando leitura

Como biblioteca:
  client = DjangoBridgeClient.from_env()
  client.heartbeat()
  client.send_message("request", "Verificar X", "Detalhes...")
  for msg in client.poll_messages():
      ...  # tratar; confirmações: client.verify_confirmation_message(msg)
      client.ack(msg)
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.request
import uuid

import interop


def _default_opener(method: str, url: str, headers: dict, body: bytes | None):
    req = urllib.request.Request(url, data=body, method=method)
    for key, value in headers.items():
        req.add_header(key, value)
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return resp.status, json.loads(resp.read() or b"{}")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw or b"{}")
        except ValueError:
            return e.code, {}


class DjangoBridgeClient:
    def __init__(self, base_url: str, token: str, device_id: str = "django",
                 mika_device_id: str = "telemovel",
                 confirmation_key: str = "", opener=None, now_fn=None):
        base = base_url.rstrip("/")
        if not base.startswith("https://") and "127.0.0.1" not in base \
                and "localhost" not in base:
            raise ValueError("VPS_BRIDGE_URL deve ser https:// "
                             "(o token não viaja em claro)")
        if not token:
            raise ValueError("token da bridge em falta (VPS_BRIDGE_TOKEN)")
        self.base_url = base
        self.token = token
        self.device_id = device_id
        self.mika_device_id = mika_device_id
        self.confirmation_key = confirmation_key or ""
        self.opener = opener or _default_opener
        self.now = now_fn or (lambda: int(time.time()))

    @classmethod
    def from_env(cls) -> "DjangoBridgeClient":
        return cls(
            base_url=os.environ.get("VPS_BRIDGE_URL", ""),
            token=os.environ.get("VPS_BRIDGE_TOKEN", ""),
            device_id=os.environ.get("DJANGO_DEVICE_ID", "django"),
            mika_device_id=os.environ.get("MIKA_DEVICE_ID", "telemovel"),
            confirmation_key=os.environ.get("MIKA_CONFIRMATION_KEY", ""),
        )

    def _call(self, method: str, path: str, body: dict | None = None) -> dict:
        data = json.dumps(body).encode() if body is not None else None
        status, parsed = self.opener(method, self.base_url + path, {
            "Authorization": f"Bearer {self.token}",
            "Content-Type": "application/json",
        }, data)
        if status >= 400:
            raise RuntimeError(f"bridge HTTP {status}: {parsed.get('error', '')}")
        return parsed

    # -- presença -----------------------------------------------------------
    def heartbeat(self) -> dict:
        return self._call("POST", "/v1/heartbeat", {
            "device_id": self.device_id, "name": "django", "kind": "django",
            "meta": {"capabilities": [interop.KIND_DJANGO_MESSAGE],
                     "channel": "mika-django/1"},
        })

    def devices(self) -> list[dict]:
        return self._call("GET", "/v1/devices").get("devices", [])

    def mika_presence(self) -> dict | None:
        for device in self.devices():
            if device.get("device_id") == self.mika_device_id:
                return device
        return None

    # -- mensagens ------------------------------------------------------------
    def send_message(self, mtype: str, subject: str, body: str,
                     reply_to: str | None = None,
                     target_device: str | None = None,
                     ttl_seconds: int | None = None) -> dict:
        """Enfileira uma mensagem para o Mika. Idempotente pelo message_id:
        repetir o envio com o mesmo id não duplica (ver send_message_id)."""
        return self._send(mtype, subject, body, uuid.uuid4().hex,
                          reply_to, target_device, ttl_seconds)

    def send_message_id(self, message_id: str, mtype: str, subject: str,
                        body: str, **kwargs) -> dict:
        return self._send(mtype, subject, body, message_id,
                          kwargs.get("reply_to"), kwargs.get("target_device"),
                          kwargs.get("ttl_seconds"))

    def _send(self, mtype, subject, body, message_id, reply_to,
              target_device, ttl_seconds, extra: dict | None = None) -> dict:
        payload = {"type": mtype, "message_id": message_id,
                   "subject": subject, "body": body}
        if reply_to:
            payload["reply_to"] = reply_to
        if extra:
            payload.update(extra)
        err, _ = interop.validate_task(interop.KIND_DJANGO_MESSAGE, payload)
        if err:
            raise ValueError(err)
        request = {
            "target_device": target_device or self.mika_device_id,
            "created_by": self.device_id,
            "kind": interop.KIND_DJANGO_MESSAGE,
            "payload": payload,
            "idempotency_key": message_id,
        }
        if ttl_seconds:
            request["ttl_seconds"] = ttl_seconds
        return self._call("POST", "/v1/tasks", request)

    def send_confirmation(self, subject_id: str, decision: str,
                          subject: str, body: str,
                          target_device: str | None = None) -> dict:
        """Emite a decisão do dono assinada. SÓ chamar depois de o dono
        aprovar/recusar de facto no cartão de aprovação do django — nunca
        por iniciativa do agente, de um follow-up ou de outra mensagem.
        Quem recebe verifica a assinatura antes de a tratar como decisão."""
        if decision not in ("approved", "denied"):
            raise ValueError("decision deve ser approved ou denied")
        target = target_device or self.mika_device_id
        message_id = uuid.uuid4().hex
        expires_at = self.now() + 600
        scope = interop.django_confirmation_scope(
            target, subject_id, decision, message_id, expires_at)
        confirmation = interop.make_confirmation(
            scope, self.confirmation_key, method="django-approval",
            confirmation_id=uuid.uuid4().hex, now=self.now(),
            ttl_seconds=expires_at - self.now())
        return self._send(
            "confirmation", subject, body, message_id, None, target,
            ttl_seconds=3600,
            extra={"decision": decision, "subject_id": subject_id,
                   "confirmation": confirmation})

    def poll_messages(self) -> list[dict]:
        """Mensagens pendentes para o django (sem claim: só saem da fila
        quando ack() as confirma; um crash não perde mensagens)."""
        tasks = self._call(
            "GET", f"/v1/tasks/pending?device_id={self.device_id}"
        ).get("tasks", [])
        return [t for t in tasks if t.get("kind") == interop.KIND_DJANGO_MESSAGE]

    def ack(self, task: dict, note: str = "") -> dict:
        return self._call("POST", f"/v1/tasks/{task['task_id']}/result", {
            "device_id": self.device_id, "status": "done",
            "result": {"ack": True, "note": note[:300], "at": self.now()},
        })

    def verify_confirmation_message(self, task: dict) -> str | None:
        """None = confirmação válida do dono para este django; senão o
        motivo. Uma mensagem 'confirmation' inválida é só texto: nunca
        aprova nada por si."""
        payload = task.get("payload") or {}
        if payload.get("type") != "confirmation":
            return "não é uma mensagem de confirmação"
        conf = payload.get("confirmation") or {}
        scope = interop.django_confirmation_scope(
            self.device_id, payload.get("subject_id", ""),
            payload.get("decision", ""), payload.get("message_id", ""),
            conf.get("expires_at", 0))
        return interop.verify_confirmation(
            conf, scope, self.confirmation_key, now=self.now())


def main(argv: list[str]) -> None:
    if not argv:
        raise SystemExit(__doc__)
    client = DjangoBridgeClient.from_env()
    cmd, args = argv[0], argv[1:]
    if cmd == "heartbeat":
        print(client.heartbeat())
    elif cmd == "devices":
        print(json.dumps(client.devices(), indent=2, ensure_ascii=False))
    elif cmd == "send" and len(args) >= 3:
        print(client.send_message(args[0], args[1], args[2]))
    elif cmd == "poll":
        for task in client.poll_messages():
            payload = task.get("payload") or {}
            print(task["task_id"], payload.get("type"),
                  payload.get("subject"), "-", payload.get("body"))
            if payload.get("type") == "confirmation":
                err = client.verify_confirmation_message(task)
                print("  confirmação:", "válida" if err is None else f"INVÁLIDA ({err})")
            if "--ack" in args:
                client.ack(task)
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
