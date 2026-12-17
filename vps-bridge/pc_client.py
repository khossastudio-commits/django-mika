#!/usr/bin/env python3
"""Cliente mínimo para os computadores falarem com a ponte (stdlib apenas).

Configuração por ambiente (nunca ponha o token no código):
  VPS_BRIDGE_URL    ex.: https://ponte.exemplo.com
  VPS_BRIDGE_TOKEN  o mesmo token do servidor
  VPS_BRIDGE_DEVICE_ID  ex.: pc-casa   (omissão: hostname)

Uso:
  python3 pc_client.py heartbeat
  python3 pc_client.py devices
  python3 pc_client.py send telemovel ping '{"msg":"olá"}'
  python3 pc_client.py pending          # tarefas para este computador
  python3 pc_client.py result <task_id>
  python3 pc_client.py watch            # heartbeat + pendentes, em ciclo
  python3 pc_client.py serve [--once]   # nó de casa inteligente: executa
                                        # smarthome.list/state (leitura livre)
                                        # e smarthome.action (só com
                                        # confirmação do dono assinada) via
                                        # Home Assistant local. Ver
                                        # smarthome_executor.py (MIKA_HA_URL,
                                        # MIKA_HA_TOKEN, MIKA_CONFIRMATION_KEY,
                                        # VPS_BRIDGE_NETWORKS=casa,escritorio)
"""

import json
import os
import socket
import sys
import time
import urllib.request

BASE = os.environ.get("VPS_BRIDGE_URL", "").rstrip("/")
TOKEN = os.environ.get("VPS_BRIDGE_TOKEN", "")
DEVICE = os.environ.get("VPS_BRIDGE_DEVICE_ID") or socket.gethostname()


def call(method: str, path: str, body: dict | None = None) -> dict:
    if not BASE.startswith("https://") and "127.0.0.1" not in BASE and "localhost" not in BASE:
        raise SystemExit("VPS_BRIDGE_URL deve ser https:// (o token não viaja em claro).")
    if not TOKEN:
        raise SystemExit("Defina VPS_BRIDGE_TOKEN no ambiente.")
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Authorization", f"Bearer {TOKEN}")
    req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read())


def heartbeat(meta: dict | None = None) -> dict:
    body = {"device_id": DEVICE, "name": DEVICE, "kind": "computer"}
    if meta:
        body["meta"] = meta
    return call("POST", "/v1/heartbeat", body)


def serve(once: bool = False) -> None:
    """Nó remoto de casa inteligente.

    Anuncia capacidades/redes no heartbeat (é assim que o Mika escolhe o nó
    certo para cada rede) e executa apenas os tipos smarthome.* através do
    executor seguro. Tipos desconhecidos são recusados com resultado
    "rejected" — nunca executados. Sem shell, sem comandos da fila.
    """
    import interop
    from smarthome_executor import SmartHomeExecutor

    executor = SmartHomeExecutor.from_env(DEVICE)
    networks = [n.strip() for n in
                os.environ.get("VPS_BRIDGE_NETWORKS", "").split(",") if n.strip()]
    meta = {"capabilities": sorted(interop.SMARTHOME_KINDS),
            "networks": networks}
    while True:
        heartbeat(meta)
        pending = call(
            "GET", f"/v1/tasks/pending?device_id={DEVICE}&claim=1")["tasks"]
        for task in pending:
            if task["kind"] in interop.SMARTHOME_KINDS:
                status, result = executor.execute(task)
            else:
                status = "rejected"
                result = {"ok": False,
                          "error": f"tipo não suportado neste nó: {task['kind']}"}
            call("POST", f"/v1/tasks/{task['task_id']}/result",
                 {"device_id": DEVICE, "status": status, "result": result})
            print(task["task_id"], task["kind"], "->", status)
        if once:
            return
        time.sleep(15)


def main(argv: list[str]) -> None:
    if not argv:
        raise SystemExit(__doc__)
    cmd, args = argv[0], argv[1:]
    if cmd == "heartbeat":
        print(heartbeat())
    elif cmd == "devices":
        print(json.dumps(call("GET", "/v1/devices"), indent=2, ensure_ascii=False))
    elif cmd == "send" and len(args) >= 2:
        payload = json.loads(args[2]) if len(args) > 2 else {}
        print(call("POST", "/v1/tasks", {
            "target_device": args[0], "created_by": DEVICE,
            "kind": args[1], "payload": payload}))
    elif cmd == "pending":
        print(json.dumps(call("GET", f"/v1/tasks/pending?device_id={DEVICE}"),
                         indent=2, ensure_ascii=False))
    elif cmd == "result" and args:
        print(call("GET", f"/v1/tasks/{args[0]}/result"))
    elif cmd == "serve":
        serve(once="--once" in args)
    elif cmd == "watch":
        # Presença contínua: o Mika/computadores vêem este PC como online.
        # Executar tarefas recebidas é decisão de quem integra: confirme
        # sempre com o dono antes de acções que alterem estado.
        while True:
            heartbeat()
            pending = call("GET", f"/v1/tasks/pending?device_id={DEVICE}")["tasks"]
            for task in pending:
                print("pendente:", task["task_id"], task["kind"], task["payload"])
            time.sleep(30)
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
