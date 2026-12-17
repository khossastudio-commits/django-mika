# Controlo Legacy Android 8 — Django Mika 2.0 v75

Data: 2026-12-17. Facto que motivou: no Honor (Android 8.0, API 26) a v72 já
conversa (login Codex OK, responde em português), mas «abre o YouTube» falhava
com `phone_unavailable` e mandava verificar helper/Wireless debugging — que
não existem no Android 8. A causa era `RunPhoneStage.connectPhone` recusar
qualquer SDK < 31 antes de tentar o que quer que fosse.

## O que foi implementado

### 1. Abrir apps por Intent directo (sem helper, sem ecrã virtual)
- Nova porta `LegacyScreenPort`
  (`app/src/main/java/com/wangzan101/mika/cap/phone/a11y/LegacyScreenPort.kt`):
  `openApp` usa `PackageManager.getLaunchIntentForPackage` +
  `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED` e
  `startActivity`. Confirma o primeiro plano pela acessibilidade quando ela
  está ligada (poll até ~5 s); sem acessibilidade devolve sucesso com hint
  honesto de que não foi verificado. Sem launch intent → `app_not_found`.
- `openLink` e `shareText` também por Intent normal na tela real
  (partilhar só abre o ecrã de partilha, não envia nada).
- `RunPhoneStage.connectPhone`: SDK < 31 devolve `LegacyScreenPort` em vez de
  lançar `PhoneUnavailable(TOO_OLD)`. O caminho moderno (helper + ecrã
  virtual, Android 12+) fica intacto.
- `LazyPhoneScreen`: se o caminho moderno não ligar, `openApp`/`openLink`
  caem para o Intent Legacy em vez de `phone_unavailable` — abrir uma app
  nunca precisou de helper. (No Android 12+ com helper a funcionar nada muda:
  continua a abrir no ecrã virtual de fundo, como desenhado.)

### 2. Nome falado → pacote
- `phone_launch_app` aceita agora `name` (ex.: «YouTube», «WhatsApp») além de
  `package`. A resolução é determinística no código
  (`core/.../cap/phone/AppTools.kt`): normaliza acentos/caixa/pontuação e
  casa exacto → prefixo → contém contra `listApps()`; ambíguo ou sem match →
  `app_not_found` com instrução para listar, sem adivinhar pacote. Um
  `package` que não é pacote (nome dito pelo utilizador) também resolve por
  nome. Prompts actualizados (`tools/phone_launch_app.md`,
  `entries/phone_launch_app.md`, `capabilities/phone.md`).

### 3. Acessibilidade Legacy na tela real
- Reutiliza o serviço já existente e já declarado no manifesto
  (`MikaAccessibilityService` / `ScreenAccessibility`, com
  `canRetrieveWindowContent`, `canPerformGestures`, descrição actualizada
  para dizer a verdade nos dois modos) e o leitor existente (`ScreenReader`,
  `NodeIds`): `snapshot()` lê as janelas da tela principal
  (`windowsOn(Display.DEFAULT_DISPLAY)`, que em API < 30 usa `getWindows()`).
- Operar: clique por nó (`ACTION_CLICK` no próprio/ancestral clicável) com
  fallback de gesto (`dispatchGesture`, API 24+), duplo clique, long press,
  escrever (`ACTION_SET_TEXT` com leitura de confirmação; campo focado ou por
  ref), apagar, scroll (`ACTION_SCROLL_FORWARD/BACKWARD` + swipe), swipe,
  gestos multi-ponto, voltar/home/recents (`performGlobalAction`).
- Sem acessibilidade: ler/operar devolve `phone_unavailable` com hint
  específico Legacy (activar em Definições → Acessibilidade → Django Mika;
  explicitamente «não menciones Wireless debugging»).
- Confirmação antes de acções sensíveis: inalterada — o gate de risco/
  confirmação vive acima da porta (`Risk.Write`, gate de irreversíveis) e
  aplica-se igual no Legacy. Os hints dizem ao modelo que o utilizador vê
  cada acção na tela real.

### 4. Mensagens honestas por versão
- `Prerequisites`: Android 8–11 já não é `SystemTooOld`; sem helper não há
  problema nenhum, só falta acessibilidade quando ela está desligada
  (`Problem.Accessibility`, com botão que abre
  `Settings.ACTION_ACCESSIBILITY_SETTINGS` pelo fluxo já existente).
  Testes `PrerequisitesTest` actualizados para a nova semântica.
- Definições → Controlo do celular em SDK < 31: cartão «Controlo Legacy
  (Android 8–11)» com passos, estado «pronto» quando a acessibilidade está
  ligada, pílula «Legacy» na lista de definições, linha de acessibilidade
  visível nas permissões.
- Strings EN/PT corrigidas: `task_too_old`, `banner_too_old*`,
  `explain_too_old*`, `phone_unavailable_reason`, descrição do serviço.
- Prompt `failure.phone_unavailable`: manda ler o hint, distingue
  Android 12+ (helper/Wireless debugging) de Android 8–11 (só
  acessibilidade; nunca mandar verificar Wireless debugging no Android 8).

### 5. Versão
- `versionCode` 74 → **75**, `versionName` 2.0, `minSdk` 26.
- Patch cumulativo `DJANGO-MIKA-2-CRASHFIX3.patch` (sem `*.patch`/`*.apk`).

## Como activar a acessibilidade no Honor (EMUI, Android 8)

1. Abrir o Django Mika → Definições → **Controlo do celular**.
2. Tocar no botão do cartão de estado («Ativar») — abre as Definições de
   Acessibilidade do sistema. (Manual: Definições do telemóvel →
   Definições avançadas → Acessibilidade; em EMUI pode estar em
   Definições → Acessibilidade directamente.)
3. Em **Serviços instalados** (ou «Serviços» / lista de serviços de
   acessibilidade), tocar em **Django Mika**.
4. Ligar o interruptor e confirmar **Permitir/OK** no diálogo do sistema.
5. Voltar ao Django Mika: o cartão deve passar a «Controlo Legacy pronto».
   Se disser «activado mas não está a correr», desligar e voltar a ligar o
   serviço (comum depois de force-stop no EMUI).
6. Testar: «abre o YouTube» → deve abrir na tela; depois «lê o ecrã» /
   pedir um clique simples.

Nota EMUI: a gestão de bateria pode matar o serviço; se ele cair sozinho,
Definições → Bateria → Início de apps → Django Mika → gerir manualmente e
permitir início automático/secundário. Isto é conselho, não foi verificado
neste aparelho.

## Limites reais (honesto)

- **Tudo na tela real**: sem ecrã virtual de fundo, o utilizador vê cada
  acção e a app aberta fica em primeiro plano. Não dá para operar «em
  segredo» nem em paralelo com o uso do telemóvel.
- **Sem screenshot** no Android 8 (`takeScreenshot` é API 30+):
  `screenshotPng()` devolve null; a leitura é pela árvore de acessibilidade.
  Apps com árvore pobre (jogos, canvas, WebView sem semântica) lêem mal.
- **Sem helper/shell**: nada de `phone_system_command`, injecção de teclas
  (Enter/Tab/setas devolvem `unsupported` honesto; voltar/home/recents,
  apagar e escrever em campos funcionam), cópias clone/work-profile,
  cold restart forçado, nem operar com ecrã bloqueado/desligado.
- Escrever usa `ACTION_SET_TEXT` (substitui o conteúdo do campo); campos que
  o recusam devolvem `type_failed` — não se rouba o clipboard do utilizador
  como fallback nesta versão.
- **Não compilado e não testado no Honor.** Goldens de prompt
  (`core/src/test/resources/prompt-surface/`) precisam de regeneração na
  compilação: `./gradlew :core:test --tests '*PromptSurface*' -PupdateSnapshots`
  (mudaram prompts e a superfície de `phone_launch_app`; o caso golden
  «bad package» passa a `app_not_found` porque «nope» resolve por nome).
- Próximo passo: compilar v75 (Manus, patch por link Drive), instalar por
  cima no Honor, activar acessibilidade pelos passos acima e testar
  «abre o YouTube» + um clique + escrever numa pesquisa.
