# Ficheiros no Django Mika — causa, correcção v78, limites

Caso real (2026-12-17 13:37 CAT): pediu um PDF, o Mika criou `conversa.pdf`
mas só respondeu em texto «O PDF está pronto: conversa.pdf». Conclusão dele:
«Parece que ele não envia ficheiros, fotos, vídeos, arquivos etc, só texto».

## Causa (verificada no código)

O sistema de anexos já existia quase todo — o que faltava era a entrega não
depender do modelo:

1. **Entrega dependia do modelo chamar `share_file`.** Não há tool de PDF:
   o modelo cria o ficheiro na sandbox (script/write_file) e só aparece cartão
   se depois chamar `share_file` (prompt `sandbox.md` já o instruía). Se não
   chamar, o ficheiro fica no `/workspace` sem registo nenhum — nem na
   conversa, nem no MCP. Foi exactamente o que aconteceu.
2. **Resposta só renderizava links markdown** `[nome](/workspace/...)` /
   `![img](/workspace/...)`. Caminho puro ou nome solto («conversa.pdf»)
   nunca virava cartão.
3. **Cartão de ficheiro sem acções**: abria no viewer interno, sem Partilhar
   nem Guardar em Downloads. Vídeo em referências caía em cartão genérico.
4. **MCP cego a parte dos ficheiros**: `mika_file` não lista; a descoberta é
   por linhas de texto em `mika_read`. Uploads do utilizador invisíveis,
   áudios gerados não subiam da conversa-filha para a mãe, e
   `taskOutput` só lia o último turno da filha.

## Correcção v78 (versionCode 78, versionName 2.0.78)

### Auto-entrega (não depende do modelo)
- `core/.../cap/sandbox/AutoDeliver.kt` (novo): lógica pura + scan limitado
  e seguro a symlinks. Extensões de entregável (pdf/doc/xls/ppt/txt/md/
  json/html/zip/apk/imagem/vídeo/áudio), profundidade ≤6, scan ≤4000
  entradas, máximo 9 ficheiros/tarefa, exclui `inbox/`, ocultos, caches
  (`node_modules`, `__pycache__`, venv…).
- `app/.../task/AutoDeliverFiles.kt` (novo) + `TaskRun`/`TaskLaunchOps`:
  snapshot do workspace no início da tarefa; antes de gravar o turno
  (incl. caminhos de falha/cancelamento que gravam turno), diff
  novos/alterados → auto-partilha pelo **mesmo caminho do `share_file`**
  (regras de contenção/tamanho/quota intactas), dedupe contra já entregues
  e contra fotos/vídeos/áudios gerados. Nunca falha a tarefa por isto.
- Prompts reforçados (`sandbox.md`, `share_file/write_file/edit_file/
  run_command.md`): criar ficheiro para o utilizador = entregar na mesma
  tarefa; nunca dizer «está pronto: nome» sem entregar.

### UI da conversa
- `FileCards`: acções **Partilhar** (Intent com content URI + grant, MIME
  por extensão) e **Guardar em Downloads** (MediaStore API 29+; clássico
  API 26–28). Strings PT/EN e restantes línguas.
- Referências na resposta: caminho puro `/workspace/...` e nome solto com
  extensão de entregável também viram cartão — **só se o ficheiro existir**
  mesmo no workspace (verificação assíncrona, sem cartão fantasma).
  Vídeo com pré-visualização.
- Caminho inverso verificado: botão + anexa fotos/vídeos/ficheiros
  (picker, FileProvider, linhas de anexo, modelo recebe) — já funcionava;
  lacunas encontradas foram corrigidas nesta versão (ver testes
  AttachmentMessage/WorkspaceRef/ViewerKinds).

### MCP (`mika_file` / `mika_read`)
- `ExternalDeskEntry.items()`: inclui uploads do utilizador (parse das
  linhas de anexo) e áudios gerados, fetcháveis por `file_id`.
- `DeskNotifier.taskOutput`: agrega ficheiros/media de **todos** os turnos
  da conversa-filha (dedupe), não só o último.

### Sugestões dinâmicas do ecrã inicial (pedido 13:43 CAT, mesma v78)
- `chat/ui/DynamicSuggestions.kt` (novo) + `EmptyIdeas`/`ChatEmptyState`:
  pool local categorizado em português (produtividade, clima/notícias,
  ficheiros, telemóvel, casa/PC, follow-ups, descobrir funcionalidades,
  criativo, social + biblioteca de exemplos), 3 de cada vez, categorias
  distintas, tocáveis para enviar.
- Rotação: semente dia + parte do dia (manhã/tarde/noite/madrugada) +
  contador de aberturas em prefs; últimas 3 excluídas → nunca o mesmo trio
  seguido. «Outras sugestões» avança.
- Sinais locais, **sem rede**: hora, acessibilidade, conectores
  Google/Facebook, computadores SSH, aparelhos de casa, follow-ups,
  funcionalidades já usadas — quem nunca usou vê «Descobre: …»;
  e-mail/calendário só com conector ligado (desligado → sugestão de ligar).
  Clima/notícias são prompts; quem busca dados é o Mika na conversa.
- As promos estáticas («Siga um criador»…) deixam de ocupar sempre os
  3 lugares.

## Testes
Escritos (não executados — sem compilar nesta ronda): `AutoDeliverTest`,
`ExternalDeskItemsTest`, `EmptyIdeasTest`, `AttachmentMessageTest`,
`WorkspaceRefTest`, `MarkdownModelTest`, `ViewerKindsTest`,
`DeskNotifierTest`, `ChatReduceDeskReportTest`. Correm na compilação;
regenerar goldens de prompt se exigido (prompts mudaram).

## Limites honestos
- **Não compilado nem testado no Honor.** Primeira compilação pode revelar
  erros menores; o teste real é pedir outra vez «Cria um documento em pdf»
  e ver o cartão aparecer mesmo se o modelo não chamar `share_file`.
- Auto-entrega tem tectos (9 ficheiros, profundidade, scan): entregável
  enterrado em subpastas profundas ou gerado fora do workspace da conversa
  continua a precisar de `share_file`.
- Nome solto na resposta só vira cartão se existir ficheiro com esse nome
  no workspace — homónimos podem apontar para o ficheiro errado.
- Guardar em Downloads no Android 8 depende da permissão de armazenamento
  clássica; sem ela, Partilhar continua a funcionar.
- Sugestões: pool local fixo (não aprende com conteúdo das conversas, só
  com sinais/uso); clima/notícias não trazem dados, só o prompt.
