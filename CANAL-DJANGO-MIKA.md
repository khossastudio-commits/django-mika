# Canal django↔Mika — v72

## Desenho
A VM do django não aceita ligações de entrada; o Mika no Honor está na mesma
tailnet (aparelho «mika», 100.107.241.100). Logo: **o Mika escuta, o django
liga**. Servidor HTTP leve (ServerSocket puro, zero dependências novas) na
porta **8769**, thread daemon com restart e backoff, arrancado no
`MikaApp.onCreate` via `deferHeavy` (Legacy Android 8: ~2 s depois da primeira
interface). Sem foreground service novo (sem notificação permanente, sem peso
no arranque).

## Segurança
- Token de 48 caracteres (SecureRandom, base64url), guardado encriptado
  AES/GCM com chave no Android Keystore (alias `mika-django-channel`, mesmo
  mecanismo das chaves de fornecedores: `KeystoreKeyCipher`).
- Só responde com `Authorization: Bearer <token>` válido, comparação em tempo
  constante (`MessageDigest.isEqual`). Sem token: **401** seco.
- Token visível só em Definições › Computadores e casa › **Canal django**
  (copiar/regenerar; regenerar invalida o anterior na hora).
- **Tarefas nunca executam sozinhas**: `POST /tarefa` regista pedido
  `pendente` + notificação, para o Sr. Denzel confirmar no telemóvel. Nada de
  enviar a terceiros/pagar/apagar/ligar sem ele.
- Escuta em todas as interfaces (tailnet + LAN); o token é a barreira.
  Registos locais JSON (máx. 500), sem segredos.

## Endpoints
- `GET /ping` → {ok, app, versionCode, aparelho, android}
- `GET /estado` → {ok, bateria, a_carregar, ecra_ligado, app_visivel, hora_ms}
- `POST /mensagem` {texto, de} → notificação + registo; {ok, id}
- `POST /tarefa` {texto} → registo pendente + notificação; {ok, id, estado}
- `GET /respostas?desde=<id>` → {ok, registos:[…]}

## Como activar / ligar
Telemóvel: instalar v72 por cima, abrir Mika, Definições › Computadores e
casa › Canal django → copiar token → entregar ao django no chat principal.
Django: token em `~/.config/django-mika/token` (600) ou `MIKA_TOKEN`;
`python3 canal-django/cliente.py ping|estado|mensagem|tarefa|respostas`
(proxy Tailscale porta 3130, host default 100.107.241.100:8769).

## Limites Android 8/EMUI
Processo morto em segundo plano = canal caído até abrir o Mika. Tirar o Mika
da optimização de bateria da EMUI ajuda. Notificações usam canal próprio
`django-channel` (criado em runtime, API 26+).

## Ficheiros
Novos: `djangochannel/DjangoChannelStore.kt`,
`djangochannel/DjangoChannelServer.kt`,
`settings/ui/DjangoChannelSection.kt`, `canal-django/cliente.py`,
`canal-django/README.md`. Alterados: `MikaApp.kt` (arranque),
`RemoteHubScreen.kt` (secção no separador Computadores),
`strings_remote_hub.xml` (pt+en), `app/build.gradle.kts` (versionCode 72).
Patch: `DJANGO-MIKA-2-V72.patch` (verificado com git apply sobre snapshot v71).

---

## Para o Manus reconstruir (blocos <3000 caracteres)
O patch tem 32 KB — vai por **link Drive** ou reconstruído a partir dos
blocos abaixo, um bloco por mensagem, nesta ordem:

**Bloco 1 — base:** versionCode 71→72 em app/build.gradle.kts. Em
MikaApp.onCreate, logo após `deferHeavy("capsule") { capsule.start() }`,
adicionar: `deferHeavy("django channel") { com.wangzan101.mika.djangochannel.DjangoChannelServer.start(this) }`.
Em RemoteHubScreen.kt, separador 0 passa a:
`0 -> { DjangoChannelSection(); RemoteDevicesSection() }`.

**Bloco 2 — strings:** em values-pt/strings_remote_hub.xml e
values/strings_remote_hub.xml (en), antes de `</resources>`, adicionar as
chaves remote_hub_django_channel, _listening (com %1$d), _starting, _note,
_copy_token, _token_copied, _regen, _regen_body, _recent. PT: «Canal
django», «A escutar na porta %1$d — o django liga-se a este telemóvel pela
tailnet.», «A arrancar o canal…», nota sobre token/confirmação, «Copiar
token», «Token copiado», «Regenerar token», corpo do diálogo, «Mensagens e
pedidos recentes». EN equivalente.

**Bloco 3 — DjangoChannelStore.kt** (pacote
com.wangzan101.mika.djangochannel): object com token()/
regenerate() — SecureRandom 36 bytes base64url NO_PADDING (48 chars),
guardado encriptado via KeystoreKeyCipher("mika-django-channel") em
filesDir/django-channel-token.bin com AtomicFiles.write(durable=true),
cache em memória; data class Record(id,tipo,texto,de,estado,ts) com
toJson(); add()/since(desdeId)/recent(limit) sobre
filesDir/django-channel-records.json (org.json JSONArray, máx. 500,
texto truncado 8000). Erros só com MikaLog.w, nunca rebentar.

**Bloco 4 — DjangoChannelServer.kt** (mesmo pacote): object, PORT=8769,
@Volatile listening, start(context) idempotente lança thread daemon
"django-channel"; loop ServerSocket(PORT).use accept → thread por pedido;
falha do socket → listening=false, sleep backoff 2s→60s, retry. Parser HTTP
manual: request line, headers (authorization, content-length), body máx.
64KB. Auth Bearer vs DjangoChannelStore.token com MessageDigest.isEqual;
falha → 401 {"ok":false,"erro":"unauthorized"}.

**Bloco 5 — rotas do servidor:** GET /ping (PackageInfo, longVersionCode
só API 28+, Build.MANUFACTURER/MODEL, VERSION.RELEASE/API); GET /estado
(bateria via ACTION_BATTERY_CHANGED sticky, PowerManager.isInteractive,
(MikaApp).foreground.visible.value protegido); GET /respostas?desde=
(store.since); POST /mensagem {texto,de} → store.add("mensagem",…,
"recebida") + notificação; POST /tarefa {texto} → store.add("tarefa",…,
"pendente") + notificação, NUNCA executar; resto 404. Resposta HTTP/1.1
JSON UTF-8, Connection: close. Notificação: NotificationCompat, canal
"django-channel" (API 26+), smallIcon R.drawable.mika_launcher_foreground,
BigTextStyle, id 10000+(recordId%10000).

**Bloco 6 — DjangoChannelSection.kt** (settings.ui): composable com
HubSectionLabel/HubCard/HubNote/HubSecondaryButton/HubConfirmDialog/
hubCopyText/hubFormatDateTime existentes; LaunchedEffect IO: start server,
ler token e recent(); mostra estado (listening/porta), token em
monospace, botões copiar e regenerar (com confirmação), lista de registos
recentes. Strings do bloco 2.

**Bloco 7 — cliente (fora do APK, não compilar):** canal-django/cliente.py
e README.md não entram no Android; ignorar na compilação.
