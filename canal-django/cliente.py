#!/usr/bin/env python3
"""Cliente django -> Mika (canal v72). Python stdlib apenas.

O django liga-se AO telemóvel (Honor, aparelho «mika» na tailnet) através do
proxy Tailscale da VM (HTTPS_PROXY com porta 3130).

Token: variável MIKA_TOKEN ou ficheiro ~/.config/django-mika/token
(fora do repo, nunca hardcoded). O token nasce no telemóvel em
Definições > Computadores e casa > Canal django.

Uso:
  cliente.py ping
  cliente.py estado
  cliente.py mensagem "texto" [--de django]
  cliente.py tarefa "texto"          # fica pendente p/ confirmação no telemóvel
  cliente.py respostas [--desde ID]
Endereço: MIKA_HOST (default 100.107.241.100), MIKA_PORT (default 8769).
"""
import argparse
import json
import os
import sys
import urllib.request

HOST = os.environ.get("MIKA_HOST", "100.107.241.100")
PORT = os.environ.get("MIKA_PORT", "8769")


def token() -> str:
    t = os.environ.get("MIKA_TOKEN", "").strip()
    if t:
        return t
    path = os.path.expanduser("~/.config/django-mika/token")
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        sys.exit(f"Sem token: define MIKA_TOKEN ou cria {path} com o token do Mika.")


def call(method: str, path: str, payload: dict | None = None) -> dict:
    url = f"http://{HOST}:{PORT}{path}"
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", f"Bearer {token()}")
    if data:
        req.add_header("Content-Type", "application/json")
    proxy = os.environ.get("HTTPS_PROXY", "")
    opener = urllib.request.build_opener()
    if proxy:
        tunnel = proxy.rsplit(":", 1)[0] + ":3130"
        opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({"http": tunnel, "https": tunnel})
        )
    try:
        with opener.open(req, timeout=20) as resp:
            return json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        return {"ok": False, "http": e.code, "erro": e.read().decode(errors="replace")}
    except OSError as e:
        return {"ok": False, "erro": f"sem ligação ao Mika ({e}) — app aberta? tailnet ligada?"}


def main() -> None:
    p = argparse.ArgumentParser(description="Cliente django -> Mika")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("ping")
    sub.add_parser("estado")
    m = sub.add_parser("mensagem"); m.add_argument("texto"); m.add_argument("--de", default="django")
    t = sub.add_parser("tarefa"); t.add_argument("texto")
    r = sub.add_parser("respostas"); r.add_argument("--desde", type=int, default=0)
    a = p.parse_args()
    if a.cmd == "ping":
        out = call("GET", "/ping")
    elif a.cmd == "estado":
        out = call("GET", "/estado")
    elif a.cmd == "mensagem":
        out = call("POST", "/mensagem", {"texto": a.texto, "de": a.de})
    elif a.cmd == "tarefa":
        out = call("POST", "/tarefa", {"texto": a.texto})
    else:
        out = call("GET", f"/respostas?desde={a.desde}")
    print(json.dumps(out, ensure_ascii=False, indent=2))
    sys.exit(0 if out.get("ok") else 1)


if __name__ == "__main__":
    main()
