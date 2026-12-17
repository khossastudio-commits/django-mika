#!/usr/bin/env python3
"""Executor seguro de casa inteligente para um nó PC (ex.: pc_client.py serve).

O nó está na rede da casa e fala HTTP local com o Home Assistant (ou API
compatível). Regras duras:

- NUNCA shell, nunca comando/serviço/URL vindos da fila. A fila só traz
  entity_id + acção de uma allowlist + parâmetros validados; o mapeamento
  acção -> serviço do Home Assistant vive aqui, no nó.
- smarthome.list / smarthome.state: leitura livre.
- smarthome.action: só com confirmação do dono assinada e válida para este
  pedido exacto (interop.verify_confirmation). Sem confirmação válida,
  recusa sem tocar no Home Assistant.
- Idempotência: cada acção executada fica num registo local (ledger) pela
  chave de idempotência; uma reentrega devolve o resultado guardado sem
  executar outra vez (trancar/desligar duas vezes não acontece por replay).
- Depois de agir, relê o estado e reporta o estado real verificado —
  "o serviço respondeu 200" não é prova de que a fechadura trancou.
- O token do Home Assistant vem do ambiente do nó e só vai no cabeçalho
  Authorization para o HA local; nunca atravessa a bridge.

Configuração (ambiente do nó):
  MIKA_HA_URL             ex.: http://homeassistant.local:8123 (rede local/
                          tailnet) ou https://... — http público é recusado
  MIKA_HA_TOKEN           token de longa duração do Home Assistant
  MIKA_CONFIRMATION_KEY   chave de confirmação do dono (>=32 caracteres)
  MIKA_SMARTHOME_LEDGER   ficheiro do registo de idempotência
                          (omissão: ~/.mika-smarthome-ledger.json)
"""

from __future__ import annotations

import ipaddress
import json
import os
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

import interop

# Domínios que o nó expõe. Tudo o resto (camera, person, automation...)
# fica fora: listar/ler/controlar só isto.
ALLOWED_DOMAINS = {"light", "switch", "fan", "lock", "cover", "climate",
                   "input_boolean", "media_player"}

# acção -> (domínios aceites, serviço HA, estado esperado após, params)
ACTION_MAP = {
    "turn_on": ({"light", "switch", "fan", "input_boolean", "media_player"},
                "turn_on", "on", {"brightness", "percentage"}),
    "turn_off": ({"light", "switch", "fan", "input_boolean", "media_player"},
                 "turn_off", "off", set()),
    "toggle": ({"light", "switch", "fan", "input_boolean"},
               "toggle", None, set()),
    "lock": ({"lock"}, "lock", "locked", set()),
    "unlock": ({"lock"}, "unlock", "unlocked", set()),
    "open_cover": ({"cover"}, "open_cover", "open", set()),
    "close_cover": ({"cover"}, "close_cover", "closed", set()),
    "stop_cover": ({"cover"}, "stop_cover", None, set()),
    "set_temperature": ({"climate"}, "set_temperature", None, {"temperature"}),
    "set_percentage": ({"fan"}, "set_percentage", None, {"percentage"}),
    "set_position": ({"cover"}, "set_cover_position", None, {"position"}),
}

PARAM_RANGES = {
    "brightness": (0, 255),
    "percentage": (0, 100),
    "position": (0, 100),
    "temperature": (5, 35),
}


def _is_private_host(host: str) -> bool:
    host = host.strip("[]").lower()
    if host in ("localhost",) or host.endswith(".local") or host.endswith(".ts.net"):
        return True
    if "." not in host:  # nome simples: LAN/MagicDNS
        return True
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    # Intervalos explícitos: ip.is_private também marca gamas de
    # documentação (203.0.113.0/24) e outras que não são rede da casa.
    private_nets = ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
                    "127.0.0.0/8", "169.254.0.0/16",
                    "100.64.0.0/10",  # Tailscale CGNAT
                    "::1/128", "fc00::/7", "fe80::/10",
                    "fd7a:115c:a1e0::/48")  # ULA Tailscale
    return any(ip in ipaddress.ip_network(net) for net in private_nets
               if ip.version == ipaddress.ip_network(net).version)


def validate_ha_url(url: str) -> str:
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("MIKA_HA_URL deve ser http(s)://host[:porta]")
    if parsed.username or parsed.password:
        raise ValueError("MIKA_HA_URL sem credenciais no URL; use MIKA_HA_TOKEN")
    if parsed.scheme == "http" and not _is_private_host(parsed.hostname):
        raise ValueError(
            "MIKA_HA_URL http só em rede local/tailnet; "
            "para endereço público use https")
    return url.rstrip("/")


def _default_opener(method: str, url: str, headers: dict, body: bytes | None):
    req = urllib.request.Request(url, data=body, method=method)
    for key, value in headers.items():
        req.add_header(key, value)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read()
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else None
        except ValueError:
            return e.code, None


class Ledger:
    """Registo local de acções já executadas, por chave de idempotência."""

    def __init__(self, path: str):
        self.path = Path(path)
        self.entries: dict = {}
        if self.path.exists():
            try:
                data = json.loads(self.path.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    self.entries = data
            except (ValueError, OSError):
                self.entries = {}  # corrompido: recomeça (acções têm TTL curto)

    def get(self, key: str):
        return self.entries.get(key)

    def put(self, key: str, result: dict) -> None:
        self.entries[key] = result
        # Tecto simples: guardar as 500 mais recentes.
        if len(self.entries) > 500:
            for old in list(self.entries)[:-500]:
                del self.entries[old]
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        tmp.write_text(json.dumps(self.entries), encoding="utf-8")
        tmp.replace(self.path)


class SmartHomeExecutor:
    def __init__(self, ha_url: str, ha_token: str, confirmation_key: str,
                 device_id: str, ledger_path: str | None = None,
                 opener=None, now_fn=None):
        self.ha_url = validate_ha_url(ha_url)
        if not ha_token:
            raise ValueError("MIKA_HA_TOKEN em falta")
        self.ha_token = ha_token
        self.confirmation_key = confirmation_key or ""
        self.device_id = device_id
        self.ledger = Ledger(ledger_path or str(
            Path.home() / ".mika-smarthome-ledger.json"))
        self.opener = opener or _default_opener
        self.now = now_fn or (lambda: int(time.time()))

    @classmethod
    def from_env(cls, device_id: str) -> "SmartHomeExecutor":
        return cls(
            ha_url=os.environ.get("MIKA_HA_URL", ""),
            ha_token=os.environ.get("MIKA_HA_TOKEN", ""),
            confirmation_key=os.environ.get("MIKA_CONFIRMATION_KEY", ""),
            device_id=device_id,
            ledger_path=os.environ.get("MIKA_SMARTHOME_LEDGER") or None,
        )

    # -- Home Assistant ---------------------------------------------------
    def _ha(self, method: str, path: str, body: dict | None = None):
        headers = {"Authorization": f"Bearer {self.ha_token}",
                   "Content-Type": "application/json"}
        data = json.dumps(body).encode() if body is not None else None
        return self.opener(method, self.ha_url + path, headers, data)

    @staticmethod
    def _entity_view(state: dict) -> dict:
        attrs = state.get("attributes") or {}
        return {
            "entity_id": state.get("entity_id"),
            "state": state.get("state"),
            "name": attrs.get("friendly_name"),
            "last_changed": state.get("last_changed"),
        }

    def _read_state(self, entity_id: str) -> dict:
        status, data = self._ha("GET", f"/api/states/{entity_id}")
        if status == 404:
            raise LookupError(f"entidade não existe neste nó: {entity_id}")
        if status != 200 or not isinstance(data, dict):
            raise RuntimeError(f"Home Assistant respondeu HTTP {status} ao ler estado")
        return data

    # -- tarefas ------------------------------------------------------------
    def execute(self, task: dict) -> tuple[str, dict]:
        """Devolve (status_para_a_bridge, resultado_estruturado)."""
        kind, payload = task.get("kind"), task.get("payload") or {}
        try:
            if kind == interop.KIND_SMARTHOME_LIST:
                return "done", self._list()
            if kind == interop.KIND_SMARTHOME_STATE:
                return "done", self._state(payload)
            if kind == interop.KIND_SMARTHOME_ACTION:
                return self._action(task, payload)
            return "rejected", {"ok": False,
                                "error": f"tipo não suportado neste nó: {kind}"}
        except LookupError as e:
            return "failed", {"ok": False, "error": str(e), "node": self.device_id}
        except Exception as e:  # rede/HA em baixo: reportar, nunca inventar
            return "failed", {"ok": False, "error": str(e)[:300],
                              "node": self.device_id}

    def _list(self) -> dict:
        status, data = self._ha("GET", "/api/states")
        if status != 200 or not isinstance(data, list):
            raise RuntimeError(f"Home Assistant respondeu HTTP {status} ao listar")
        entities = [self._entity_view(s) for s in data
                    if isinstance(s, dict)
                    and str(s.get("entity_id", "")).split(".")[0] in ALLOWED_DOMAINS]
        return {"ok": True, "node": self.device_id,
                "entities": entities[:200], "truncated": len(entities) > 200,
                "read_at": self.now()}

    def _state(self, payload: dict) -> dict:
        entity_id = payload.get("entity_id", "")
        domain = entity_id.split(".")[0] if "." in entity_id else ""
        if domain not in ALLOWED_DOMAINS:
            raise LookupError(f"domínio não exposto neste nó: {domain or entity_id}")
        view = self._entity_view(self._read_state(entity_id))
        return {"ok": True, "node": self.device_id, "entity": view,
                "read_at": self.now()}

    def _action(self, task: dict, payload: dict) -> tuple[str, dict]:
        entity_id = payload.get("entity_id", "")
        action = payload.get("action", "")
        params = payload.get("params") or {}
        idempotency_key = task.get("idempotency_key") or ""

        def refused(reason: str) -> tuple[str, dict]:
            return "rejected", {"ok": False, "error": reason,
                                "entity_id": entity_id, "action": action,
                                "node": self.device_id, "executed": False}

        if action not in ACTION_MAP:
            return refused(f"acção não permitida: {action!r}")
        domains, service, expected_state, allowed_params = ACTION_MAP[action]
        domain = entity_id.split(".")[0] if "." in entity_id else ""
        if domain not in domains:
            return refused(f"acção {action} não se aplica a {entity_id}")
        unknown = set(params) - allowed_params
        if unknown:
            return refused(f"parâmetros não permitidos para {action}: {sorted(unknown)}")
        for key, value in params.items():
            if key in PARAM_RANGES:
                try:
                    number = float(value)
                except (TypeError, ValueError):
                    return refused(f"params.{key} deve ser número")
                low, high = PARAM_RANGES[key]
                if not (low <= number <= high):
                    return refused(f"params.{key} fora do intervalo {low}–{high}")
        if not idempotency_key:
            return refused("smarthome.action exige idempotency_key")

        # Replay/reentrega: já executado com esta chave -> resultado guardado,
        # sem tocar outra vez no dispositivo.
        previous = self.ledger.get(idempotency_key)
        if previous is not None:
            return "done", {**previous, "deduplicated": True}

        conf = payload.get("confirmation") or {}
        scope = interop.smarthome_scope(
            self.device_id, entity_id, action, params,
            idempotency_key, conf.get("expires_at", 0))
        err = interop.verify_confirmation(conf, scope, self.confirmation_key,
                                          now=self.now())
        if err:
            return refused(f"confirmação do dono inválida: {err}")

        before = self._entity_view(self._read_state(entity_id))
        body = {"entity_id": entity_id}
        for key, value in params.items():
            body[key] = float(value) if key == "temperature" else int(value) \
                if isinstance(value, (int, str)) and str(value).lstrip("-").isdigit() \
                else value
        status, _ = self._ha("POST", f"/api/services/{domain}/{service}", body)
        if status not in (200, 201):
            return "failed", {"ok": False, "executed": False,
                              "error": f"Home Assistant respondeu HTTP {status} ao agir",
                              "entity_id": entity_id, "action": action,
                              "state_before": before, "node": self.device_id}
        after = self._entity_view(self._read_state(entity_id))
        verified = None if expected_state is None \
            else after.get("state") == expected_state
        result = {
            "ok": True, "executed": True, "deduplicated": False,
            "entity_id": entity_id, "action": action, "params": params,
            "state_before": before, "state_after": after,
            "verified": verified, "node": self.device_id,
            "confirmation_id": conf.get("confirmation_id"),
            "executed_at": self.now(),
        }
        # Gravar ANTES de responder à bridge: se a resposta se perder, a
        # reentrega encontra o registo e não executa outra vez.
        self.ledger.put(idempotency_key, result)
        return "done", result
