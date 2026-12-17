#!/usr/bin/env python3
"""Canal django -> Django Mika no telemovel do Sr. Denzel (MCP remoto, tailnet).
Uso:
  mika-remote.py tools
  mika-remote.py send "palavras exactas do Sr. Denzel"
  mika-remote.py read [cursor]
Token em .private/mika-token.txt (600). Nunca imprimir o token.
"""
import json, sys, urllib.request, pathlib

BASE = "https://mika-1.tail79e44e.ts.net/mcp"
TOKEN = (pathlib.Path(__file__).parent / ".private" / "mika-token.txt").read_text().strip()

def call(method, params, _id=1):
    req = urllib.request.Request(BASE, data=json.dumps(
        {"jsonrpc": "2.0", "id": _id, "method": method, "params": params}).encode(),
        headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json",
                 "Accept": "application/json, text/event-stream"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)

def tool(name, args):
    d = call("tools/call", {"name": name, "arguments": args})
    res = d.get("result", {})
    for c in res.get("content", []):
        if c.get("type") == "text":
            print(c["text"])
    if res.get("isError"):
        print("(erro reportado pelo Mika)", file=sys.stderr)

if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "tools"
    if cmd == "tools":
        d = call("tools/list", {})
        print([t["name"] for t in d["result"]["tools"]])
    elif cmd == "send":
        tool("mika_send", {"text": sys.argv[2]})
    elif cmd == "read":
        args = {"cursor": sys.argv[2]} if len(sys.argv) > 2 else {}
        tool("mika_read", args)
    else:
        sys.exit(__doc__)
