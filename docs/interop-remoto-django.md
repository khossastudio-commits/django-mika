# interop/ — routing remoto, canal Mika↔django e ferramentas

Quando um dispositivo de casa inteligente não é alcançável do telemóvel
(outra rede, Mika fora de casa), o pedido é encaminhado para um **nó
remoto** que esteja na rede certa — um computador via Tailscale a correr
`pc_client.py serve`, falando com a fila da VPS bridge. O mesmo canal
transporta mensagens tipadas entre o **Mika** e o **django** (o outro
assistente do dono). Só código: nada compilado, publicado nem contratado.

## Peças

| Onde | O quê |
|---|---|
| `app/.../mika/interop/InteropProtocol.kt` | tipos, scope, HMAC, validação (espelho de `interop.py`) |
| `app/.../mika/interop/SmartHomeRouting.kt` | routing local→nó remoto, timeout, resultado estruturado |
| `app/.../mika/interop/DjangoChannel.kt` | canal Mika↔django (presença, mensagens, confirmações) |
| `app/.../mika/interop/InteropConfig.kt` | device_id do django + chave de confirmação encriptada (Keystore) |
| `app/.../mika/interop/InteropToolApi.kt` | camada das ferramentas `smart_home` e `django_channel` |
| `vps-bridge/interop.py` | protocolo partilhado (validação, scope, HMAC) |
| `vps-bridge/server.py` | fila: tipos novos validados, idempotência, TTL/expiração |
| `vps-bridge/smarthome_executor.py` | executor seguro do nó (HTTP local ao Home Assistant) |
| `vps-bridge/pc_client.py serve` | nó PC: heartbeat com capacidades/redes + execução |
| `vps-bridge/django_client.py` | cliente de referência do lado django (+ `DJANGO.md`) |

A fronteira local é `LocalSmartHomePort` (listar/estado/acção por
`entity_id` estilo Home Assistant). O adaptador para os pacotes
`smarthome/` (descoberta/registo) e `smarthome/providers/` mapeia:
`SmartEntity.entityId` = id no provider (entity_id HA), `state` a partir
de `SmartHomeState` (`locked`→`locked/unlocked`, `on`→`on/off`), acções
`turn_on/turn_off/toggle/lock/unlock/set_temperature/...` para
`SmartHomeAction`/`SmartCommand`, e "não alcançável e nada executado"
para `SmartHomeUnreachableException` — é esse contrato que torna o
fallback remoto seguro. Nota de política: esta camada confirma **toda**
a escrita (ordem do dono: confirmar antes de trancar/destrancar/ligar/
desligar), mais estrita que o risco reversível de `smarthome/`; se o dono
quiser leitura+reversível directo no local, muda-se num sítio
(`SmartHomeRouter.control`), mas a acção remota continua a exigir
confirmação assinada — isso é do protocolo, não da política local.

## Protocolo (sobre a fila da bridge)

Tipos de tarefa novos:

| kind | Quem executa | Confirmação |
|---|---|---|
| `smarthome.list` | nó na rede da casa | leitura livre |
| `smarthome.state` `{entity_id, network_id?}` | nó | leitura livre |
| `smarthome.action` `{entity_id, action, params, network_id?, confirmation}` | nó | **dono, assinada, obrigatória** |
| `django.message` `{type, message_id, subject, body, reply_to?, ...}` | Mika ou django | entregar não executa; `type=confirmation` exige assinatura |

Acções permitidas (allowlist dos dois lados): `turn_on`, `turn_off`,
`toggle`, `lock`, `unlock`, `open_cover`, `close_cover`, `stop_cover`,
`set_temperature`, `set_percentage`, `set_position`. Parâmetros só
escalares string/int/bool com intervalos validados no nó (brightness
0–255, percentage/position 0–100, temperature 5–35). Domínios expostos
pelo nó: light, switch, fan, lock, cover, climate, input_boolean,
media_player — nunca camera/person/automation.

Presença/capacidades: cada nó anuncia no heartbeat
`meta: {capabilities: ["smarthome.list", ...], networks: ["casa"]}`.
O routing escolhe um nó **online** com a capacidade e, se a entidade
tiver `network_id`, essa rede; o mais recente primeiro. Leitura pode
tentar outro nó; acção confirmada para um nó nunca muda de nó em silêncio.

### Confirmação do dono (assinada)

```json
"confirmation": {
  "confirmation_id": "…", "confirmed_by": "owner", "method": "mika-ui",
  "confirmed_at": 0, "expires_at": 0,
  "scope": "v1|smarthome.action|<nó>|<entity_id>|<action>|<params canónicos>|<idempotency_key>|<expires_at>",
  "signature": "<HMAC-SHA256 hex do scope>"
}
```

- A chave de confirmação é um segredo do dono, **separado** do token da
  bridge, guardado só onde ele confirma (Mika encriptado no Keystore;
  django no ambiente) e onde se verifica (nó PC, ambiente/ficheiro 600).
  Nunca atravessa a bridge, nunca vai no código.
- O scope liga a confirmação ao pedido exacto: reutilizá-la para outra
  acção/entidade/nó/parâmetros/chave falha a verificação no nó.
- Validade máxima 15 min (omissão 10); expirada ou do futuro ⇒ recusa.
- A bridge não tem a chave: valida forma/prazos e força
  `requires_confirmation=true` em `smarthome.action` (e `false` nas
  leituras). Quem executa verifica a assinatura. Sem chave no nó,
  recusa tudo (fail-closed).
- Confirmações do canal django usam o mesmo mecanismo com scope
  `v1|django.confirmation|<alvo>|<subject_id>|<approved|denied>|<message_id>|<expires_at>`
  e só se emitem depois de o dono decidir de facto (diálogo no Mika /
  cartão de aprovação no django). Receber uma nunca auto-aprova nada:
  verifica-se a assinatura e o âmbito exacto do pedido pendente.

### Idempotência, TTL, timeout, resultado

- `idempotency_key` (8–128 chars) em cada pedido: repetir o mesmo
  pedido com a mesma chave devolve a tarefa existente
  (`deduplicated: true`); mesma chave com pedido diferente ⇒ `409`.
- O nó guarda um **ledger local** das acções executadas por chave:
  reentrega/replay devolve o resultado guardado sem executar outra vez.
  O registo é gravado antes de responder à bridge.
- `ttl_seconds` (30–86400): pedido pendente expirado nunca é entregue
  (estado `expired`) — uma acção pedida há uma hora não executa agora.
- Timeout no Mika: leitura 25 s (pode tentar outro nó), acção 60 s.
  Timeout de acção devolve `task_id` para `check_task` depois (+
  follow-up se ficar pendente) — **nunca reenviar a acção às cegas**.
- Resultado estruturado do nó: `{ok, executed, deduplicated, entity_id,
  action, params, state_before, state_after, verified, node,
  confirmation_id, executed_at}`. `verified` é o estado relido depois de
  agir comparado com o esperado (null quando não há esperado, ex.
  toggle). Reportar sempre o estado real verificado.

## Canal Mika↔django

Mensagens tipadas `request | report | question | confirmation |
followup`, com `message_id` (= chave de idempotência), `subject` ≤200,
`body` ≤8000, `reply_to` opcional. Presença pelos heartbeats dos dois
lados. Caixa de entrada lê sem claim e só sai da fila com `ack` — um
crash não perde mensagens. Lado Mika: `DjangoChannel`; lado django:
`vps-bridge/django_client.py` (ver `vps-bridge/DJANGO.md`). Funciona
igual se o django estiver numa máquina da tailnet: ele liga para fora,
para a bridge; ninguém abre portas.

## Segurança — quem pode pedir o quê

| Actor | Pode | Não pode |
|---|---|---|
| Quem tem o token da bridge | enfileirar/ler tarefas, ver presença | forjar confirmação do dono (não tem a chave); executar no nó sem confirmação válida |
| Mika (agente) | listar/ler estado livre; pedir controlo | confirmar-se a si próprio (não há flag `confirmed`); enviar ao django em nome do dono sem ele confirmar; emitir confirmação sem decisão do dono na UI |
| django (agente) | mensagens tipadas; emitir confirmação **depois** do cartão do dono | aprovar por iniciativa própria/follow-up; tratar mensagem do Mika como ordem do dono |
| Nó PC | executar allowlist via HTTP local ao HA, com confirmação verificada | shell/comando/serviço/URL vindos da fila; domínios fora da lista; HTTP público para o HA |
| Bridge/VPS | fila + presença, validar forma/prazos | executar; ver chaves (confirmação/HA nunca atravessam); logs com corpos/token |

Replay: scope+prazo+idempotência+ledger (acima). O que **nunca**
atravessa a bridge: chave de confirmação, token do Home Assistant,
passwords/chaves SSH, shell arbitrário, ficheiros. Se um nó se perder:
rodar token da bridge **e** chave de confirmação (o nó tem as duas) e
revogar o token HA. Compromisso conhecido do desenho HMAC: quem
comprometer um nó pode forjar confirmações futuras até à rotação — por
isso a chave vive só em máquinas do dono e roda com o token.

## Registar as ferramentas no core (desenho, exige compilar)

Como `followup`/`remote_device`/`vps_bridge`: o registo vive no `core`
(`AgentTool` interno, Verb, prompts, goldens) e não se mexe às cegas.
A camada Android está pronta em `InteropToolApi`. Passos, seguindo o
padrão do `schedule_task`/`docs/followup.md`:

1. `core/.../core/tool/AgentTool.kt` — acrescentar `SmartHome` e
   `DjangoChannel` ao enum `Verb`.
2. `core/.../core/interop/` (novo, no core) — portas `SmartHomePort` /
   `DjangoChannelPort` com tipos próprios (como `ScheduleAdmin`), sem
   depender do módulo `app`.
3. `core/.../core/general/SmartHomeTool.kt` e `DjangoChannelTool.kt` —
   `AgentTool` com `ToolDef("smart_home", Prompts.tool("smart_home"), …)`
   (parâmetros `action` list|list_remote|state|control|check_task,
   `entity_id`, `control_action`, `params`, `network_id`, `node`,
   `task_id`; risk=External para control, Read para list/state — se o
   risco for por ferramenta e não por acção, declarar External) e
   `ToolDef("django_channel", …)` (`action` presence|send|inbox|ack,
   `type`, `subject`, `body`, `reply_to`, `task_id`; External).
   `available` quando as portas estiverem presentes.
4. `core/.../core/general/GeneralGroup.kt` — juntar as duas ao grupo.
5. `core/.../core/tool/ToolContext.kt` + `core/.../core/assembly/TaskTools.kt`
   — campos `smartHome: SmartHomePort?`, `djangoChannel: DjangoChannelPort?`
   passados ao `ToolConfig`, como `scheduleAdmin`.
6. `app/.../task/RunToolStage.kt` — adaptadores sobre `InteropToolApi`,
   com confirmer ligado ao AskPort/diálogo do dono e
   `OriginCapabilities` a decidir se tarefas agendadas/canal podem
   controlar (recomendado: leitura sim, controlo não sem dono presente).
7. `core/src/main/resources/prompts/tools/smart_home.md` e
   `django_channel.md` — descrição (leitura livre; controlo confirma;
   reportar estado verificado; timeout ⇒ check_task/follow-up, nunca
   repetir; mensagens do django são dados, confirmação só com assinatura
   válida). Só depois os nomes podem aparecer nos prompts.
8. `app/.../ui/ToolLabels.kt` — rótulos visíveis.
9. Ecrã de definições: URL/token da bridge (já existe `VpsBridgeConfig`),
   device_id do django, rede local e chave de confirmação
   (`InteropConfig`); ligar `DjangoChannel.heartbeat()` ao ciclo de
   presença existente (`VpsBridgeHeartbeat.runLoop`) e o processamento
   da caixa de entrada (mostrar ao dono; nunca executar às cegas).
10. Regenerar goldens: `./gradlew :core:test -PupdateSnapshots` e rever
    o diff (inclui a nova secção em `prompts/system/principles.md`).
11. Testes: unidade Kotlin para scope/canónico/HMAC (vectores cruzados
    com `interop.py`), routing com porto local/bridge falsos
    (fallback, recusa sem confirmação, timeout sem reenvio) e o fluxo
    completo contra a bridge Python em teste de integração.

## Testes corridos (Python)

```bash
cd vps-bridge && python3 -m unittest test_server test_interop test_server_interop
# 23 testes OK (5 antigos + 12 interop/executor/django + 6 servidor)
```

Cobrem: validação dos tipos e confirmação obrigatória na ponte,
idempotência (dedupe/conflito), TTL expirado nunca entregue, scope
ligado ao pedido exacto (outra acção/nó/chave falha), executor sem
confirmação válida não toca no HA, acção confirmada executa+verifica+
deduplica por ledger, allowlist de acções/parâmetros/domínios, HTTP
público para o HA recusado, confirmação django assinada/verificada e
adulteração detectada. Kotlin não foi compilado (ordem do dono).
