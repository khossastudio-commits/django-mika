#!/usr/bin/env python3
"""Protocolo de interoperabilidade Mika <-> nós remotos <-> django.

Tipos de tarefa sobre a fila da VPS bridge (ver README.md e
docs/interop-remoto-django.md na raiz do Mika):

  smarthome.list    leitura livre: listar entidades da rede do nó
  smarthome.state   leitura livre: estado de uma entidade
  smarthome.action  escrita: SÓ com confirmação do dono assinada (HMAC)
                    registada no pedido; sem confirmação válida o nó recusa
  django.message    mensagem tipada Mika<->django (request/report/question/
                    confirmation/followup); uma "confirmation" só vale com
                    assinatura válida e nunca é auto-aprovada por quem recebe

Confirmação do dono
-------------------
Objecto `confirmation` no payload:
  {confirmation_id, confirmed_by: "owner", method, confirmed_at,
   expires_at, scope, signature}

`signature` é HMAC-SHA256 (hex) sobre `scope`, com a chave de confirmação
do dono — um segredo SEPARADO do token da bridge, gerado pelo dono e
guardado só onde ele confirma (Mika, encriptado no Keystore; django) e
onde se verifica (nó PC, variável de ambiente/ficheiro 600). Nunca vai no
código, nunca atravessa a bridge. A bridge (servidor) NÃO tem a chave:
valida só forma e prazos; quem executa verifica a assinatura.

O `scope` liga a confirmação ao pedido exacto (alvo, entidade, acção,
parâmetros, chave de idempotência e prazo): reutilizar a confirmação para
outra acção/entidade/nó falha a verificação. Validade máxima 15 minutos.

Parâmetros de acção: só escalares string/int/bool (sem floats), para a
forma canónica JSON ser idêntica em Python e Kotlin.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import re
import time

KIND_SMARTHOME_LIST = "smarthome.list"
KIND_SMARTHOME_STATE = "smarthome.state"
KIND_SMARTHOME_ACTION = "smarthome.action"
KIND_DJANGO_MESSAGE = "django.message"

SMARTHOME_KINDS = {KIND_SMARTHOME_LIST, KIND_SMARTHOME_STATE, KIND_SMARTHOME_ACTION}
READ_ONLY_KINDS = {KIND_SMARTHOME_LIST, KIND_SMARTHOME_STATE}

ENTITY_RE = re.compile(r"^[a-z][a-z0-9_]*\.[a-z0-9_]+$")
ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
IDEMPOTENCY_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")

# Acções permitidas (o executor do nó mapeia para serviços concretos;
# qualquer outra acção é recusada dos dois lados). Nunca shell, nunca
# serviço arbitrário vindo da fila.
ALLOWED_ACTIONS = {
    "turn_on", "turn_off", "toggle",
    "lock", "unlock",
    "open_cover", "close_cover", "stop_cover",
    "set_temperature", "set_percentage", "set_position",
}

DJANGO_MESSAGE_TYPES = {"request", "report", "question", "confirmation", "followup"}

MAX_CONFIRMATION_TTL_SECONDS = 15 * 60
CLOCK_SKEW_SECONDS = 300


def canonical_params(params: dict) -> str:
    """JSON canónico: chaves ordenadas, sem espaços. Igual no Kotlin."""
    return json.dumps(params, sort_keys=True, separators=(",", ":"),
                      ensure_ascii=False)


def smarthome_scope(target_device: str, entity_id: str, action: str,
                    params: dict, idempotency_key: str, expires_at: int) -> str:
    return "|".join([
        "v1", KIND_SMARTHOME_ACTION, target_device, entity_id, action,
        canonical_params(params), idempotency_key, str(expires_at),
    ])


def django_confirmation_scope(target_device: str, subject_id: str,
                              decision: str, idempotency_key: str,
                              expires_at: int) -> str:
    return "|".join([
        "v1", "django.confirmation", target_device, subject_id, decision,
        idempotency_key, str(expires_at),
    ])


def sign_scope(scope: str, confirmation_key: str) -> str:
    return hmac.new(confirmation_key.encode("utf-8"),
                    scope.encode("utf-8"), hashlib.sha256).hexdigest()


def make_confirmation(scope: str, confirmation_key: str, method: str,
                      confirmation_id: str, now: int | None = None,
                      ttl_seconds: int = 600) -> dict:
    """Assina uma confirmação. SÓ chamar depois de o dono confirmar de facto
    (diálogo no Mika / cartão de aprovação no django) — nunca por iniciativa
    do agente, de um follow-up ou de outra mensagem."""
    if len(confirmation_key) < 32:
        raise ValueError("chave de confirmação demasiado curta (mín. 32)")
    ttl = max(30, min(ttl_seconds, MAX_CONFIRMATION_TTL_SECONDS))
    issued = int(now if now is not None else time.time())
    return {
        "confirmation_id": confirmation_id,
        "confirmed_by": "owner",
        "method": method,
        "confirmed_at": issued,
        "expires_at": issued + ttl,
        "scope": scope,
        "signature": sign_scope(scope, confirmation_key),
    }


def confirmation_shape_error(conf) -> str | None:
    """Validação de forma/prazos sem a chave (é o que o servidor faz)."""
    if not isinstance(conf, dict):
        return "confirmation em falta ou inválida"
    if conf.get("confirmed_by") != "owner":
        return "confirmation.confirmed_by deve ser 'owner'"
    if not isinstance(conf.get("confirmation_id"), str) \
            or not IDEMPOTENCY_RE.match(conf["confirmation_id"]):
        return "confirmation.confirmation_id inválido"
    if not isinstance(conf.get("method"), str) or not conf["method"]:
        return "confirmation.method em falta"
    confirmed_at, expires_at = conf.get("confirmed_at"), conf.get("expires_at")
    if not isinstance(confirmed_at, int) or not isinstance(expires_at, int):
        return "confirmation.confirmed_at/expires_at devem ser epoch (s)"
    if expires_at <= confirmed_at:
        return "confirmation já expirada ao ser emitida"
    if expires_at - confirmed_at > MAX_CONFIRMATION_TTL_SECONDS:
        return "confirmation com validade superior a 15 minutos"
    if not isinstance(conf.get("scope"), str) or not conf["scope"]:
        return "confirmation.scope em falta"
    sig = conf.get("signature")
    if not isinstance(sig, str) or not re.fullmatch(r"[0-9a-f]{64}", sig):
        return "confirmation.signature deve ser HMAC-SHA256 em hex"
    return None


def verify_confirmation(conf, expected_scope: str, confirmation_key: str,
                        now: int | None = None) -> str | None:
    """Verificação completa no nó que executa. None = válida; senão o motivo
    da recusa. Sem chave configurada, recusa sempre (fail-closed)."""
    err = confirmation_shape_error(conf)
    if err:
        return err
    if not confirmation_key or len(confirmation_key) < 32:
        return "nó sem chave de confirmação configurada: acção recusada"
    current = int(now if now is not None else time.time())
    if conf["confirmed_at"] > current + CLOCK_SKEW_SECONDS:
        return "confirmation emitida no futuro"
    if conf["expires_at"] <= current:
        return "confirmation expirada"
    if not hmac.compare_digest(conf["scope"], expected_scope):
        return "confirmation não corresponde a este pedido (scope diferente)"
    expected_sig = sign_scope(expected_scope, confirmation_key)
    if not hmac.compare_digest(conf["signature"], expected_sig):
        return "assinatura da confirmation inválida"
    return None


def _params_error(params) -> str | None:
    if not isinstance(params, dict):
        return "params deve ser um objecto"
    if len(params) > 8:
        return "params com demasiadas chaves"
    for key, value in params.items():
        if not isinstance(key, str) or not re.fullmatch(r"[a-z][a-z0-9_]{0,31}", key):
            return f"params: chave inválida {key!r}"
        if isinstance(value, bool) or isinstance(value, int):
            continue
        if isinstance(value, str) and len(value) <= 64:
            continue
        return f"params.{key}: só string/int/bool (sem floats nem objectos)"
    return None


def validate_task(kind: str, payload: dict) -> tuple[str | None, bool | None]:
    """Valida os tipos conhecidos. Devolve (erro, requires_confirmation_forçado).

    Tipos desconhecidos devolvem (None, None): a bridge continua genérica,
    mas nenhum executor deve executar tipos que não conhece.
    """
    if kind in (KIND_SMARTHOME_LIST, KIND_SMARTHOME_STATE):
        if kind == KIND_SMARTHOME_STATE:
            entity = payload.get("entity_id")
            if not isinstance(entity, str) or not ENTITY_RE.match(entity):
                return "smarthome.state: entity_id inválido (ex.: light.sala)", None
        network = payload.get("network_id")
        if network is not None and not (isinstance(network, str) and ID_RE.match(network)):
            return "network_id inválido", None
        # Leitura é livre: quem cria não pode transformar leitura em
        # pedido de confirmação nem o contrário.
        return None, False

    if kind == KIND_SMARTHOME_ACTION:
        entity = payload.get("entity_id")
        if not isinstance(entity, str) or not ENTITY_RE.match(entity):
            return "smarthome.action: entity_id inválido (ex.: lock.porta)", None
        action = payload.get("action")
        if action not in ALLOWED_ACTIONS:
            return f"smarthome.action: acção não permitida {action!r}", None
        err = _params_error(payload.get("params") or {})
        if err:
            return err, None
        network = payload.get("network_id")
        if network is not None and not (isinstance(network, str) and ID_RE.match(network)):
            return "network_id inválido", None
        err = confirmation_shape_error(payload.get("confirmation"))
        if err:
            return f"smarthome.action exige confirmação do dono: {err}", None
        return None, True

    if kind == KIND_DJANGO_MESSAGE:
        mtype = payload.get("type")
        if mtype not in DJANGO_MESSAGE_TYPES:
            return f"django.message: type deve ser um de {sorted(DJANGO_MESSAGE_TYPES)}", None
        message_id = payload.get("message_id")
        if not isinstance(message_id, str) or not IDEMPOTENCY_RE.match(message_id):
            return "django.message: message_id inválido", None
        subject, body = payload.get("subject"), payload.get("body")
        if not isinstance(subject, str) or not (1 <= len(subject) <= 200):
            return "django.message: subject de 1 a 200 caracteres", None
        if not isinstance(body, str) or len(body) > 8000:
            return "django.message: body até 8000 caracteres", None
        reply_to = payload.get("reply_to")
        if reply_to is not None and not (isinstance(reply_to, str)
                                         and IDEMPOTENCY_RE.match(reply_to)):
            return "django.message: reply_to inválido", None
        if mtype == "confirmation":
            if payload.get("decision") not in ("approved", "denied"):
                return "django.message confirmation: decision approved|denied", None
            subject_id = payload.get("subject_id")
            if not isinstance(subject_id, str) or not IDEMPOTENCY_RE.match(subject_id):
                return "django.message confirmation: subject_id inválido", None
            err = confirmation_shape_error(payload.get("confirmation"))
            if err:
                return f"django.message confirmation: {err}", None
        # Entregar uma mensagem não executa nada: a confirmação que ela
        # transporta é verificada por quem a recebe, nunca auto-aprovada.
        return None, False

    return None, None
