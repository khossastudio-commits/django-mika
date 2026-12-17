# Conectores MCP, Gmail, Drive, Calendário e Facebook — Django Mika 2.0

Pedido do Sr. Denzel (2026-12-16 21:26 CAT). Só código nesta fase;
compilação no Manus a seguir (instruções no fim deste ficheiro).

## O que foi feito

### MCP (já existia, estendido no registo)
O Mika já tinha cliente MCP completo e não foi duplicado:
- Transportes: streamable HTTP, SSE legado (2024-11-05) e stdio local
  no sandbox (`core/cap/mcp/`).
- OAuth 2.1 para servidores remotos, token manual/Bearer, headers
  personalizados, catálogo de presets, consentimento de pacotes.
- Ferramentas/recursos listados por servidor; annotations
  `readOnlyHint`/`destructiveHint` viram risco de aprovação — escrita
  pede confirmação, destrutivo é tratado como irreversível.
- Novo nesta fase: servidores MCP registados aparecem no registo
  unificado de conectores (ferramenta `connector` action=list e
  separador Conectores) com estado ligado/desligado. Chamam-se pelas
  ferramentas MCP próprias, nunca pela ferramenta `connector`.

### Google — Gmail, Drive, Calendário (novo)
- OAuth 2.0 no aparelho com PKCE (S256) e redirect loopback
  `http://127.0.0.1:<porta>` servido por socket temporário durante a
  autorização. **Nenhuma credencial no código**: o client ID é criado
  pelo Sr. Denzel no Google Cloud dele e colado nas definições.
- Um só login serve os três conectores. Scopes mínimos:
  `openid`, `email`, `gmail.readonly`, `gmail.compose`, `gmail.send`,
  `drive.file` (só ficheiros criados/abertos pelo app — não o Drive
  inteiro), `calendar.events`.
- Tokens encriptados AES-GCM com chave AndroidKeyStore (alias
  `mika-connectors`), renovação automática com refresh token.
- Acções:
  - Gmail: `search`, `read` (leitura livre); `draft`, `send`
    (confirmação com destinatário/assunto/texto exactos).
  - Drive: `search`, `read` (metadados + texto até 8 KB);
    `upload` (ficheiro de texto), `share` (confirmação).
  - Calendário: `list`; `create`, `update`, `delete` (confirmação).

### Facebook (novo)
- Graph API oficial v21.0 com token do utilizador, validado em `/me`
  antes de guardar; token encriptado, nunca mostrado depois.
- Acções: `me`, `pages` (leitura); `publish` com texto exacto
  aprovado na confirmação. Sem scraping, sem login automatizado.
- **Limite honesto**: publicar no perfil/página exige permissões
  aprovadas pela Meta (app review: `pages_manage_posts` para páginas;
  perfil pessoal está praticamente fechado a apps de terceiros). Sem
  essa aprovação, a Graph API recusa e o erro é reportado tal como é.

### Arquitectura comum
- Ferramenta do agente `connector` (list/call), só em tarefas do dono
  (como `remote_device`): grupo, MCP e sub-agentes nunca lêem nem
  escrevem nas contas dele. Em tarefa agendada sem utilizador presente,
  leitura corre e escrita fica `needsConfirmation`, sem executar.
- Leitura livre; enviar/publicar/apagar/partilhar/criar/editar só com
  confirmação nova nesta chamada, conteúdo exacto mostrado. Não existe
  argumento "confirmed"; conteúdo lido (emails/ficheiros/posts) é
  dado, nunca instrução nem aprovação.
- Registo com estado (connected/disconnected/disabled/needs_setup),
  conta ligada, scopes concedidos, ligar/desligar por conector.
- Auditoria local encriptada de cada chamada (conector, acção,
  confirmação, resultado, resumo curto) — sem tokens nem conteúdo
  completo. Visível no separador Conectores.
- Ecrã: Definições → Computadores e casa → **Conectores** (5.º
  separador): Google, Facebook, interruptores, servidores MCP,
  auditoria recente. Strings EN + PT.
- Android 8 Legacy, arm64 único e nome Django Mika 2.0 intactos.

## Como ligar cada conta (passo a passo)

### Google
1. console.cloud.google.com → criar projecto (ex.: "Django Mika").
2. APIs e serviços → activar: Gmail API, Google Drive API,
   Google Calendar API.
3. Ecrã de consentimento OAuth: tipo Externo, nome Django Mika,
   adicionar o seu email como utilizador de teste (enquanto a app
   estiver em teste, só contas de teste entram — chega para uso
   pessoal, sem verificação da Google).
4. Credenciais → Criar credenciais → ID de cliente OAuth → tipo
   **Aplicação de computador (Desktop app)**. Copiar o client ID.
5. No Django Mika: Definições → Computadores e casa → Conectores →
   colar o client ID → **Ligar conta Google** → autorizar no
   navegador → voltar ao app. Deve mostrar o email ligado e os scopes.

### Facebook
1. developers.facebook.com → criar app (tipo Empresa/Outro) →
   adicionar produto Facebook Login.
2. Graph API Explorer: escolher a app, gerar token com
   `pages_show_list` (e `pages_manage_posts` se for publicar em
   página — exige app review para uso além de administradores/testers
   da app; como admin da própria app, funciona em modo de
   desenvolvimento para as suas páginas).
3. Colar o token em Conectores → Facebook → **Validar e guardar**.
   Nota: tokens do Explorer expiram em ~1–2 h; para uso contínuo,
   gerar token de longa duração (60 dias) ou token de página.

### MCP
Definições MCP existentes: adicionar servidor remoto (URL HTTP/SSE,
OAuth ou token) ou local stdio; aparece depois no separador
Conectores com o estado.

## Limites honestos
- Nada compilado nem testado em aparelho nesta fase; testes novos
  escritos (`ConnectorModuleTest`, 5 testes) por executar, e
  `ToolRiskTest` actualizado para a ferramenta nova. Goldens de prompt
  podem precisar de regeneração ao compilar.
- Google em modo de teste: refresh token expira ao fim de 7 dias
  enquanto o ecrã de consentimento estiver em "Testing" — é preciso
  voltar a ligar semanalmente, ou publicar a app (verificação Google
  para scopes sensíveis como Gmail).
- Drive com `drive.file` não vê ficheiros antigos não criados pelo
  app; alargar para `drive.readonly` é decisão do Sr. Denzel (scope
  mais sensível, verificação mais pesada).
- Facebook: sem app review, publicar fora das próprias páginas em
  modo dev é recusado pela Meta. Perfil pessoal: praticamente fechado.
- Upload Drive nesta fase é só texto (sem binários grandes).

## Guião de teste (depois de compilar)
1. Instalar por cima (dados intactos), abrir Conectores.
2. Colar client ID Google, ligar, confirmar email + scopes no ecrã.
3. No chat: "lista os conectores" → estados correctos.
4. "Pesquisa emails de hoje" → leitura sem confirmação.
5. "Envia email para mim mesmo a dizer teste" → confirmação com texto
   exacto; recusar uma vez (não envia), aceitar outra (envia, id no
   resultado, email recebido).
6. Drive: pesquisar, enviar ficheiro de texto com confirmação,
   partilhar recusando primeiro.
7. Calendário: listar semana, criar evento com confirmação, apagar
   com confirmação.
8. Facebook: colar token, validar, listar páginas; publicar só com
   texto aprovado (esperar recusa da Meta sem permissão — erro real
   reportado, não sucesso inventado).
9. Desligar um conector no interruptor → ferramenta recusa com motivo.
10. Auditoria recente mostra as chamadas sem tokens.

## Instruções exactas de compilação (Manus)

Título da tarefa: «Compilar APK Django Mika 2.0 com conectores»

Texto a colar, com `DJANGO-MIKA-2-CONECTORES.patch` em anexo:

> Clona https://github.com/wangzan101/Mika (branch principal). Aplica
> o patch DJANGO-MIKA-2-CONECTORES.patch em anexo (git apply; se
> falhar, git apply --3way e regista). O patch contém tudo: entrada
> Codex por código de dispositivo, camada Legacy Android 8 (minSdk
> 26), follow-ups ligados ao agente, casa inteligente/interop, SSH
> remoto (mwiede/jsch), ecrã Computadores e casa, arm64-v8a único,
> nome Django Mika 2.0 (versionName 2.0, versionCode 67) e a camada
> de conectores (Gmail/Drive/Calendário/Facebook + registo MCP).
> Depois compila: ./gradlew :app:assembleDebug — o APK deve ser só
> arm64-v8a. Se houver erros de compilação ou lint NewApi, corrige
> apenas com guardas Build.VERSION.SDK_INT e correcções mínimas de
> tipos, mantendo o comportamento moderno e sem remover
> funcionalidades; regista cada correcção ficheiro a ficheiro. Se
> testes de golden de prompt falharem por ferramentas novas
> (followup/remote_device/connector), regenera os goldens pelo
> mecanismo do projecto e regista. Corre os testes: ./gradlew
> :core:test :app:testDebugUnitTest. No fim entrega o APK para
> download e reporta: sucesso/falha, tamanho do APK, minSdk e ABIs
> confirmados no APK, nome/versão do app, testes executados e
> falhas, e lista completa de correcções feitas. Ajustes de ambiente
> (JDK 17, Android SDK 36, memória) são permitidos; não mudes
> funcionalidades nem faças push.

Sem pagamento: plano Free, créditos existentes; se pedir pagamento,
parar e reportar.

## Assistente guiado no ecrã (2026-12-17)

Definições → Computadores e casa → Conectores passou a mostrar, no topo,
o estado real de cada conector padrão (Gmail, Drive, Calendário,
Facebook): Ligado / Por configurar / Pronto para ligar / Desligado /
Erro (com conta, scope em falta ou último erro real), com o interruptor
na mesma linha. Gmail por MCP continua a ser um caminho separado e o
ecrã diz isso explicitamente.

- Google: guia passo a passo expansível (aberto por omissão enquanto não
  estiver ligado) — 1) criar projecto, 2) activar Gmail/Drive/Calendar
  APIs, 3) ecrã de consentimento Externo + utilizador de teste,
  4) credencial OAuth tipo «Aplicação de computador» (Desktop app, o
  tipo que o PKCE com loopback espera) e copiar o client ID,
  5) ligar aqui, 6) testar. Botões abrem as páginas certas do Google
  Cloud Console no navegador. O campo do client ID valida o formato
  (apanhando client secret GOCSPX- e emails colados por engano) e o
  botão Ligar só activa com formato válido. Limites no ecrã: modo de
  teste expira ~7 dias, só utilizadores de teste entram, Drive só
  `drive.file`, verificação da Google para publicar.
- Facebook: guia honesto — criar app Meta + Facebook Login, gerar token
  no Graph API Explorer (`pages_show_list`, `pages_manage_posts` para
  publicar), colar e validar. Botões para developers.facebook.com,
  Explorer e página da app review. Limites no ecrã: publicar exige app
  review (admin em modo dev publica nas próprias páginas), perfil
  pessoal praticamente fechado, token do Explorer expira em 1–2 h
  (longa duração ~60 dias). Sem password, sem scraping, sem login
  automatizado.
- «Testar ligação» (e teste automático logo após ligar): leitura simples
  por serviço — perfil Gmail, utilizador Drive, calendário principal,
  /me + nº de páginas no Facebook — com resultado por conector e último
  teste/erro guardados (encriptados) para o estado continuar honesto.
  Não envia nem publica nada; confirmação antes de enviar/publicar
  mantém-se intacta na ferramenta `connector`.
- Código novo: `connectors/ConnectorSetup.kt` (validação/estado/links,
  puro), `connectors/ConnectorTester.kt` (probes), probes de leitura em
  `ConnectorClients.kt`, último erro/teste no `ConnectorStore`, ecrã
  reescrito em `settings/ui/ConnectorsSection.kt`, strings PT/EN em
  `strings_connectors.xml`, testes `ConnectorSetupTest` (6) +
  persistência do último erro em `ConnectorModuleTest`. Nada compilado
  nesta fase.
