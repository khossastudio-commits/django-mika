# Follow-ups ligados ao agente — o sexto ponto

**Data:** 16 Dez 2026, noite. **Ordem do Sr. Denzel:** «Vamos explorar o
sexto» — follow-ups ligados ao agente, não só o motor. Só código; nada
compilado, publicado nem gasto. Android 8 Legacy e moderno mantidos.

Patch completo (Codex + Legacy + follow-ups/remoto/VPS + casa inteligente +
esta ligação): `CODEX-LEGACY-FOLLOWUP-SMARTHOME-AGENT.patch`

## Como ficou ligado, de ponta a ponta

1. **Ferramenta do agente `followup`** — registada no core como as outras
   ferramentas (Verb, grupo geral, ToolContext/TaskTools, rótulo UI EN/ZH/PT,
   descrição em `prompts/tools/followup.md`). Operações: `create`, `list`,
   `cancel`, `complete`, sempre limitadas à conversa actual — o detalhe de um
   follow-up é contexto privado dessa conversa. Parâmetros: título, detalhe,
   tipo (`awaiting_reply`/`deadline`/`verification`), hora ISO 8601 com fuso,
   prazo real separado, o que verificar, passo irreversível pendente,
   repetição limitada. O resultado devolve id, hora de disparo, se o alarme é
   exacto e se foi duplicado. Validações: hora futura com fuso, prazo nunca
   antes do aviso, repetição exige tecto.
2. **Gatilhos automáticos no comportamento** — regras novas em
   `prompts/system/principles.md`: quando o agente deixa algo pendente (à
   espera de resposta, prazo, verificação posterior), cria o follow-up
   sozinho e diz ao utilizador quando, só depois de a ferramenta confirmar;
   quando resolve, fecha com `complete`; quando o utilizador manda largar,
   `cancel`. E o contrário também está escrito: não transformar tudo em
   follow-up — nada pendente, já resolvido, mensagem comum sem resposta
   esperada, ou lembrete/tarefa futura pedida (isso é `schedule_task`) não
   gera follow-up. Um follow-up aberto por assunto.
3. **Disparo com contexto** — ao disparar, o agente retoma na conversa de
   origem com: tarefa original, o que verificar (instrução guardada ou a
   genérica do tipo), tentativa x/y, prazo real, último relatório anterior, e
   as três saídas — concluir (`complete`), reagendar limitado, ou escalar a
   pedir decisão. Verifica de facto antes de reportar; nunca assume resolvido.
   **Regra dura intacta:** acção irreversível (enviar, pagar, apagar, ligar,
   publicar) nunca se repete no disparo; fica registada só para ser perguntada
   com confirmação nova e detalhes exactos.
4. **Protecções no motor** (`FollowUpPolicy.kt`, lógica pura testável):
   - Anti-duplicados em duas camadas (adaptador e motor): mesma conversa +
     título normalizado + tipo ainda aberto devolve o existente, sem segundo
     alarme; pedido para mais cedo antecipa a hora.
   - Tecto duro de 20 tentativas (pedir mais é cortado, não recusado). Ao
     esgotar, disparo final escala: relatório a pedir decisão do utilizador,
     sem novo alarme.
   - Horas de descanso configuráveis (omissão 22:00–07:00 local): disparo
     dentro da janela adia para o fim dela sem gastar tentativa. Excepção:
     prazo real dentro da janela dispara a tempo — aviso de prazo não dorme.
   - Histórico por follow-up: criado, disparou, reportado, reagendado,
     concluído, cancelado, escalado — com hora e nota, persistido, tecto de
     50 eventos.
   - Origens: UI, canais e tarefas agendadas podem criar/fechar (a retomada
     corre sem assistência e tem de poder fechar o ciclo); MCP e sub-agentes
     não. Criar follow-up não é irreversível; anti-duplicados + tecto travam
     cadeias.

## Exemplos de uso reais

- **Resposta pendente:** candidatura enviada à ANJE → follow-up
  `awaiting_reply` para daqui a 3 dias, verificar caixa de entrada e spam;
  passo irreversível registado: «enviar follow-up por e-mail» — ao disparar,
  se não houver resposta, reporta e pergunta antes de enviar.
- **Prazo Allianz MoveNow (18 Dez 19:00):** follow-up `deadline` com aviso a
  17 Dez de manhã e prazo real registado — tempo de gravar o vídeo e
  submeter; dentro das horas de descanso, a excepção de prazo dispara a tempo.
- **Verificação de entrega:** APK posto no Drive → follow-up `verification`
  para confirmar que o link abre e foi descarregado; resolvido, fecha-se com
  `complete` e fica no histórico.

## Limites honestos

- **Nada compilado nem testado em aparelho** (ordem: só código). Sintaxe
  revista à mão; testes novos escritos (13) mas não executados.
- Ao compilar: regenerar goldens de prompt (`:core:test -PupdateSnapshots`,
  rever o diff) e juntar `"followup"` a dois conjuntos do `ToolRiskTest`,
  que vão falhar até lá — registado, não escondido.
- `exactAlarm=false` só avisa o modelo no resultado; não há ecrã de permissão
  de alarmes exactos como no `schedule_task`.
- Cadeia de follow-ups com títulos sempre novos em corridas sem assistência
  é mitigada (anti-duplicados, tecto, prompt), não eliminada por construção.
- Bloco de contexto e relatório de escalação estão em português no código;
  mover para strings localizadas quando houver compilação.
- Horas de descanso configuráveis por API do motor; ainda sem ecrã de
  definições.

## O que testar quando compilar

1. `./gradlew :core:test -PupdateSnapshots` + rever goldens; corrigir
   `ToolRiskTest`; `:app:testDebugUnitTest --tests "*followup*"`.
2. No Honor: pedir algo que deixe pendente → confirmar que cria follow-up e
   diz a hora; `list` mostra-o; disparar (hora curta) → retoma, verifica,
   reporta, fecha com `complete`.
3. Duplicado: repetir o mesmo pendente → devolve o existente, um só alarme.
4. Horas de descanso: disparo às 23:00 adia para as 07:00; prazo real às
   23:30 dispara a tempo.
5. Irreversível: follow-up com passo de envio pendente dispara e pergunta —
   nunca envia sozinho.
6. Reiniciar o telemóvel com follow-up pendente → rearma e dispara.
