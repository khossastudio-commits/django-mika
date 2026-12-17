# Mika VPS Bridge — ponte sempre ligada

Servidor pequeno que vive numa VPS básica e faz de ponto de encontro entre o
**Mika no telemóvel Android** e os **computadores do dono**: cada lado
anuncia presença (heartbeat), deixa tarefas para o outro e recolhe
resultados — mesmo quando um dos lados está desligado ou sem rede no momento
em que a tarefa é criada. A VPS não executa nada: é só fila + presença.

Python 3, **apenas biblioteca padrão** (sem `pip install`): corre em
qualquer VPS barata com Python 3.10+. Persistência em SQLite.

## Arquitectura

```
┌──────────────────┐        HTTPS + token        ┌─────────────────────┐
│  Telemóvel       │ ──────────────────────────▶ │  VPS básica         │
│  Mika (Android)  │   heartbeat / tarefas /     │  Caddy (TLS, :443)  │
│  vpsbridge/      │   resultados                │    └▶ server.py     │
└──────────────────┘                             │       (127.0.0.1)   │
┌──────────────────┐        HTTPS + token        │       SQLite        │
│  Computadores    │ ──────────────────────────▶ │  fila + presença    │
│  pc_client.py    │                             └─────────────────────┘
└──────────────────┘
```

- Nenhum lado precisa de IP público nem de abrir portas em casa: todos
  ligam **para fora**, para a VPS. É por isso que funciona atrás de NAT e
  com dados móveis.
- A fila guarda tarefas até o dispositivo de destino as recolher; os
  resultados ficam guardados até quem pediu os ler (limpeza automática das
  tarefas concluídas após 7 dias, configurável).
- Presença: um dispositivo é `online` se fez heartbeat nos últimos 2 minutos.

## API (REST JSON)

Todos os endpoints `/v1/*` exigem `Authorization: Bearer <token>`.

| Método | Rota | Corpo / notas |
|---|---|---|
| GET | `/health` | sem auth, devolve só `{"ok": true}` |
| POST | `/v1/heartbeat` | `{device_id, name?, kind?, meta?}` |
| GET | `/v1/devices` | dispositivos, `online`, `last_seen` |
| POST | `/v1/tasks` | `{target_device, kind, payload?, created_by?, requires_confirmation?, idempotency_key?, ttl_seconds?}` → `201 {task_id}` (repetir a chave com o mesmo pedido devolve a tarefa existente, `deduplicated: true`; com pedido diferente, `409`) |
| GET | `/v1/tasks/pending?device_id=X` | pendentes para X (`&claim=1` marca entregues) |
| GET | `/v1/tasks/<id>` | tarefa completa |
| POST | `/v1/tasks/<id>/result` | `{device_id, status: done\|failed\|rejected, result?}` |
| GET | `/v1/tasks/<id>/result` | estado + resultado |

`device_id`: letras, dígitos, `.`, `_`, `-` (ex.: `telemovel`, `pc-casa`).
`kind`: minúsculas com `_`/`.`/`-` (ex.: `ping`, `open_url`).
`requires_confirmation` é **`true` por omissão**: quem executa deve pedir
confirmação ao dono antes de qualquer acção que altere estado; só se
dispensa explicitamente para tarefas inofensivas de leitura.

Limites: corpo máximo 256 KB por pedido (`VPS_BRIDGE_MAX_BODY`), 50 tarefas
pendentes por leitura. Logs só com método/caminho/estado — nunca token nem
corpos de pedidos. `ttl_seconds` (30–86400): tarefa pendente expirada nunca
é entregue (estado `expired`).

### Tipos interop (casa inteligente + canal django)

Validados pelo servidor (`interop.py`, ao lado de `server.py` — sem ele,
estes tipos são recusados e o resto da fila continua):

| kind | Regra |
|---|---|
| `smarthome.list` / `smarthome.state` | leitura livre (`requires_confirmation` forçado a `false`) |
| `smarthome.action` | exige confirmação do dono assinada (HMAC) no payload; `requires_confirmation` forçado a `true`; o nó verifica a assinatura — a bridge não tem a chave |
| `django.message` | mensagem tipada Mika↔django (`request/report/question/confirmation/followup`); `confirmation` exige assinatura |

Protocolo completo, scope da confirmação, idempotência/ledger e matriz de
segurança: `docs/interop-remoto-django.md` na raiz do Mika. Lado django:
`DJANGO.md` nesta pasta.

## Instalação numa VPS básica

Pré-requisitos: uma VPS qualquer (1 vCPU / 512 MB chega), um domínio ou
subdomínio a apontar para ela (para o certificado TLS), Python 3.

```bash
# 1) Utilizador e pastas
sudo useradd --system --home /opt/mika-vps-bridge --shell /usr/sbin/nologin mika-bridge
sudo mkdir -p /opt/mika-vps-bridge /etc/mika-vps-bridge
sudo cp server.py interop.py /opt/mika-vps-bridge/
sudo chown -R mika-bridge:mika-bridge /opt/mika-vps-bridge

# 2) Gerar o token (guardar uma cópia no gestor de palavras-passe do dono;
#    é este token que se cola no Mika e nos computadores)
python3 -c "import secrets; print(secrets.token_urlsafe(48))" | sudo tee /etc/mika-vps-bridge/token >/dev/null
sudo chown mika-bridge /etc/mika-vps-bridge/token
sudo chmod 600 /etc/mika-vps-bridge/token

# 3) systemd (exemplo completo em examples/mika-vps-bridge.service)
sudo cp examples/mika-vps-bridge.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now mika-vps-bridge
curl -s http://127.0.0.1:8787/health        # {"ok": true}

# 4) TLS com Caddy (certificado automático; exemplo em examples/Caddyfile)
#    Instalar o Caddy, pôr o domínio no Caddyfile, recarregar.
sudo systemctl reload caddy
curl -s https://ponte.exemplo.com/health    # {"ok": true}

# 5) Firewall: só SSH + 443 (+80 para o desafio do certificado)
sudo ufw allow OpenSSH
sudo ufw allow 80,443/tcp
sudo ufw enable
```

O `server.py` escuta só em `127.0.0.1:8787`; quem fala com a Internet é o
Caddy, na 443. A porta 8787 **nunca** deve ficar exposta.

Alternativa sem Caddy: TLS directo no processo com
`VPS_BRIDGE_TLS_CERT`/`VPS_BRIDGE_TLS_KEY` (ex.: certificados do certbot) e
`VPS_BRIDGE_HOST=0.0.0.0`, `VPS_BRIDGE_PORT=443` (precisa de
`CAP_NET_BIND_SERVICE` ou correr atrás de proxy na mesma — o Caddy é mais
simples e renova sozinho).

### Configuração (variáveis de ambiente)

| Variável | Omisso | Notas |
|---|---|---|
| `VPS_BRIDGE_TOKEN` / `VPS_BRIDGE_TOKEN_FILE` | — | obrigatório, ≥32 caracteres |
| `VPS_BRIDGE_HOST` / `VPS_BRIDGE_PORT` | `127.0.0.1` / `8787` | |
| `VPS_BRIDGE_DB` | `./vps-bridge.db` | SQLite |
| `VPS_BRIDGE_MAX_BODY` | `262144` | bytes por pedido |
| `VPS_BRIDGE_TASK_TTL_DAYS` | `7` | limpeza de concluídas |
| `VPS_BRIDGE_TLS_CERT` / `VPS_BRIDGE_TLS_KEY` | — | TLS directo (opcional) |

## Segurança

- **Um token, três sítios**: servidor (ficheiro `600`), Mika (guardado
  encriptado com a chave do Android Keystore), computadores (variável de
  ambiente). Quem tiver o token pode ler/criar tarefas — trate-o como uma
  palavra-passe. Nunca o ponha no código nem no git (o `.gitignore` desta
  pasta cobre `token`, `*.db`, `.env`).
- **Nunca sem TLS**: em HTTP simples o token viaja em claro e qualquer rede
  no caminho o lê. O cliente Android recusa URLs `http://` (excepto
  localhost para desenvolvimento).
- **Rotação**: gerar token novo, substituir no ficheiro da VPS,
  `systemctl restart mika-vps-bridge`, actualizar no Mika e nos
  computadores. Faça-o se algum dispositivo se perder.
- **Confirmação antes de executar**: a ponte transporta pedidos, não ordens
  cegas. O cliente Android pede confirmação ao dono para tarefas que
  alterem estado e recusa tipos desconhecidos; faça o mesmo nos
  computadores.
- O servidor corre como utilizador sem privilégios, com endurecimento
  systemd no exemplo, e só a 443 fica aberta na firewall.

## Como cada lado se liga

**Mika (Android)** — pacote `app/src/main/java/com/wangzan101/mika/vpsbridge/`:
configurar URL (`https://ponte.exemplo.com`), token e `device_id`
(ex.: `telemovel`); heartbeat periódico, envio de tarefas, recolha de
resultados e processamento de pendentes com confirmação. Ver os comentários
no pacote para o ponto de ligação (ferramenta `vps_bridge` do agente e
registo do receptor de alarmes no manifesto).

**Computadores** — `pc_client.py` (stdlib apenas):

```bash
export VPS_BRIDGE_URL=https://ponte.exemplo.com
export VPS_BRIDGE_TOKEN=<token>
export VPS_BRIDGE_DEVICE_ID=pc-casa
python3 pc_client.py heartbeat
python3 pc_client.py devices
python3 pc_client.py send telemovel ping '{"msg":"olá"}'
python3 pc_client.py result <task_id>
python3 pc_client.py watch        # presença contínua + lista pendentes

# Nó de casa inteligente (PC na rede da casa, Home Assistant local):
export MIKA_HA_URL=http://homeassistant.local:8123   # http só local/tailnet
export MIKA_HA_TOKEN=<token de longa duração do HA>
export MIKA_CONFIRMATION_KEY=<chave do dono, ≥32 caracteres>
export VPS_BRIDGE_NETWORKS=casa
python3 pc_client.py serve        # executa smarthome.* com confirmação verificada
```

## Testes

```bash
cd vps-bridge && python3 -m unittest test_server test_interop test_server_interop -v
```

Sobe o servidor numa porta efémera com token de teste e base temporária:
auth, presença, fluxo tarefa→resultado completo, claim, validação e limites,
mais os tipos interop (confirmação obrigatória, idempotência, TTL) e o
executor do nó/cliente django com Home Assistant e bridge falsos.

## O que falta (decisão do dono)

- Contratar a VPS e o domínio/subdomínio, e fazer a instalação acima.
- Ligar o pacote Android à interface de definições e à ferramenta do agente
  (pontos exactos documentados no pacote `vpsbridge/`).
- Gerar a chave de confirmação do dono e pô-la no Mika, no django e nos
  nós PC (nunca no código nem na bridge); ligar o ecrã de definições e
  registar as ferramentas `smart_home`/`django_channel` no core
  (passos em `docs/interop-remoto-django.md`).
