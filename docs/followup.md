# followup/ — motor de follow-ups

Verificações futuras de assuntos pendentes (à espera de resposta, prazo a
aproximar-se, confirmar um resultado), para o Mika executar, verificar e
reportar em vez de deixar cair o que ficou por resolver.

## O que já funciona

- **Modelo** (`FollowUp.kt`): id, conversa de origem, título/contexto, tipo
  (`AwaitingReply` / `Deadline` / `Verification`), quando disparar, prazo real
  opcional, estado (`Pending` / `Reported` / `Done` / `Cancelled`), tentativas,
  repetição opcional com tecto, instrução de verificação e o passo irreversível
  que ficou por fazer (só para ser perguntado — ver regra dura).
- **Persistência** (`FollowUpStore.kt`): `followups-v1.json` em `filesDir`,
  substituição atómica (`AtomicFiles`, como o `FileTriggerStore`), ficheiro
  corrompido vai para quarentena. Sem segredos no registo.
- **Agendamento** (`FollowUps.kt`): um alarme do `AlarmManager` para o próximo
  pendente; exacto quando permitido (API 31+ exige `SCHEDULE_EXACT_ALARM`, já
  declarado no manifesto; abaixo disso exacto sempre — minSdk 26), com recuo
  para inexacto se a permissão faltar/for revogada. Rearmado no arranque,
  actualização da app, mudança de hora/fuso e mudança da permissão de alarmes
  exactos, nos mesmos pontos do `TriggerRuntime` (`BootRestoreReceiver`).
  Follow-ups vencidos com o telemóvel desligado disparam no rearm.
- **Disparo** (`FollowUpAlarmReceiver` → `FollowUps.fireDue`): grava a
  tentativa antes de agir (crash não duplica), retoma o agente na conversa de
  origem via `TaskService.startTrigger` para verificar o estado real e
  reportar; sem conversa ou se a retomada falhar, deixa o relatório na
  conversa, notifica e empurra para o canal do dono se houver. Repetição
  reagenda a partir do disparo, até ao tecto de tentativas.
- **Regra dura** (`FollowUpSafety`): disparar nunca repete acção irreversível
  (enviar, pagar, apagar sem volta, ligar, publicar). Só verificar, reportar e
  pedir confirmação nova. A instrução de retomada diz o mesmo ao modelo.

## API pública

```kotlin
val saved = FollowUps.create(context, FollowUpRequest(
    title = "Resposta da ANJE à candidatura",
    detail = "Candidatura enviada a 11 Dez; verificar caixa de entrada e spam.",
    kind = FollowUpKind.AwaitingReply,
    dueAtMs = System.currentTimeMillis() + 3 * 24 * 3600_000L,
    threadId = conversationId,
    irreversibleAction = "Enviar follow-up por e-mail à ANJE",
))
FollowUps.list(context, threadId = conversationId)
FollowUps.cancel(context, saved.id)
FollowUps.complete(context, saved.id)
```

Só dizer ao utilizador que ficou agendado depois de `create` devolver.

## Ferramenta `followup` do agente

Passos 1–8 **feitos** (registo de ponta a ponta, seguindo o padrão do
`schedule_task`); faltam os passos 9–10 (goldens e testes), que exigem
compilar. Notas da implementação:

- Anti-duplicados vive no adaptador (`LocalFollowUpPort`, no app), não no
  motor: mesma conversa + título normalizado (sem acentos/caixa/pontuação) +
  mesmo tipo, havendo um aberto, devolve o existente (`duplicate=true`) em vez
  de agendar outro. Verificação e criação são atómicas sobre o monitor do
  motor. Se o existente já disparou (`reported`) e é preciso outra verificação,
  completar/cancelar primeiro e criar de novo — ou usar
  `repeatMinutes`+`maxAttempts` logo na criação.
- Quem pode criar (decisão em `OriginCapabilities`): UI, canal privado, canal
  em grupo e tarefas agendadas — incluindo a própria retomada de um follow-up,
  que corre como Trigger/Unattended e por isso a ferramenta **não** está na
  lista de exclusão de `Unattended` do `RunAssembler` (ao contrário do
  `schedule_task`). MCP e sub-agentes não podem. Listar/cancelar/completar é
  limitado à conversa actual.
- Repetir sem `maxAttempts` usa tecto de 3 (o motor trata 1 como "não repete").

Passos originais:

1. `core/.../core/tool/AgentTool.kt` — acrescentar `FollowUp` ao enum `Verb`.
2. `core/.../core/followup/` (novo, no core) — porta `FollowUpPort`
   (create/list/cancel/complete por conversa, como `ScheduleAdmin` em
   `core/trigger/ScheduleAdmin.kt`) e os tipos de pedido/resposta partilhados.
   Nota: o modelo `FollowUp` actual vive no módulo `app`; a porta no core deve
   expor tipos próprios e o adaptador no app traduz para `FollowUps`.
3. `core/.../core/general/FollowUpTool.kt` — `AgentTool` com
   `ToolDef("followup", Prompts.tool("followup"), …)`, parâmetros
   `op` (create/list/cancel/complete), `title`, `detail`, `kind`, `at`
   (ISO 8601 com fuso), `deadlineAt`, `check`, `irreversibleAction`,
   `repeatMinutes`, `maxAttempts`, `followUpId`. `available` quando a porta
   estiver presente. Resultado inclui id, hora de disparo e se o alarme é
   exacto (`FollowUps.canScheduleExactly`).
4. `core/.../core/general/GeneralGroup.kt` — juntar a ferramenta ao grupo geral.
5. `core/.../core/tool/ToolContext.kt` + `core/.../core/assembly/TaskTools.kt`
   — campo/parâmetro `followUps: FollowUpPort?` passado ao `ToolConfig`,
   como `scheduleAdmin`.
6. `app/.../task/RunToolStage.kt` — passar o adaptador
   (`FollowUps`-backed, limitado à conversa actual) onde hoje passa
   `scheduleAdmin = LocalScheduleAdmin(service)`, respeitando
   `OriginCapabilities` (decidir: tarefas agendadas/canal podem criar
   follow-ups? A retomada já corre como tarefa agendada).
7. `core/src/main/resources/prompts/tools/followup.md` — descrição da
   ferramenta (quando criar: resposta/prazo/verificação pendente; regra dura;
   agendar prazos com antecedência). Só depois disto é que o nome da
   ferramenta pode aparecer nos prompts (há teste que o verifica).
8. `app/.../ui/ToolLabels.kt` — rótulo visível da ferramenta, se aplicável.
9. Regenerar goldens: `./gradlew :core:test -PupdateSnapshots` e rever o diff
   (o mesmo vale já para a alteração em `prompts/system/principles.md`).
10. Testes: unidade para store/engine (disparo, repetição, cancelamento,
    regra dura) e um teste de ecrã/fluxo se houver UI de follow-ups.

Até os passos 9–10 fecharem (compilar, regenerar goldens, testes), tratar o
registo como não verificado em execução.
