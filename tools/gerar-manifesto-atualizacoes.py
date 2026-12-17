#!/usr/bin/env python3
"""Gera update-manifest.json (skills + prompts) para actualização remota do Django Mika.

Uso: python3 tools/gerar-manifesto-atualizacoes.py [versao] ["changelog em português"]
Sem argumentos: versão lê-se de app/build.gradle.kts (versionName), changelog genérico.
O manifesto vai para a raiz do repo; o app lê-o de raw.githubusercontent.com/<repo>/main/
e descarrega cada ficheiro de .../main/core/src/main/resources/<path>.
"""
import hashlib, json, pathlib, re, sys, datetime

ROOT = pathlib.Path(__file__).resolve().parent.parent
RES = ROOT / "core/src/main/resources"
EXTS = {".md", ".txt", ".json", ".py", ".sh", ".js", ".ts"}

def version_name() -> str:
    text = (ROOT / "app/build.gradle.kts").read_text()
    m = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    return m.group(1) if m else "2.0"

version = sys.argv[1] if len(sys.argv) > 1 else version_name()
changelog = sys.argv[2] if len(sys.argv) > 2 else f"Skills e prompts da versão {version}."

files = []
for kind in ("prompts", "skills"):
    for p in sorted((RES / kind).rglob("*")):
        if not p.is_file() or p.suffix.lower() not in EXTS:
            continue
        data = p.read_bytes()
        files.append({
            "path": f"{kind}/{p.relative_to(RES / kind).as_posix()}",
            "sha256": hashlib.sha256(data).hexdigest(),
            "size": len(data),
            "kind": "prompt" if kind == "prompts" else "skill",
        })

manifest = {
    "version": version,
    "generatedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "changelogPt": changelog,
    "files": files,
}
out = ROOT / "update-manifest.json"
out.write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + "\n")
print(f"{out}: versão {version}, {len(files)} ficheiros, {sum(f['size'] for f in files)} bytes")
