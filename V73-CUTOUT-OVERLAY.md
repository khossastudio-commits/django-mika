# v73 — cutout/overlay Android 8

## Crash
v69 no Honor (STF-L09, API 26): `NoSuchFieldError: layoutInDisplayCutoutMode`
em `OverlayHost.open:171`, via TeachChip→TeachRuntime. O campo e as constantes
`LAYOUT_IN_DISPLAY_CUTOUT_MODE_*` só existem da API 28; o código escolhia
ALWAYS (API 30+) vs SHORT_EDGES (API 28+) mas acedia ao campo também na
API 26/27, e fora do try/catch — matava o processo.

## Correcções (4 ficheiros, nenhuma função removida)
1. `OverlayHost.kt` — campo só com `SDK_INT>=28` (ALWAYS só >=30); corpo
   inteiro de `open()` em try/catch `Throwable` → log + `null` + destroy dos
   owners. Overlay/teach/capsule degradam sem matar o processo, em qualquer API.
2. `PocketGuardManager.kt` — mesmo campo sem guarda no ramo else; agora
   >=30 ALWAYS+fitInsets, 28–29 SHORT_EDGES, <28 nada; catch `RuntimeException`
   → `Throwable` (NoSuchFieldError é Error).
3. `AuthenticatedBrowserDownloads.kt` — risco real achado na auditoria:
   `MediaStore.Downloads`/`VOLUME_EXTERNAL_PRIMARY` (API 29) na construção,
   e `BrowserDownloads.list()` toca nisto sempre → NoClassDefFoundError na
   API 26 ao abrir downloads. Colecção nullable com guarda >=29; create/list/
   clean/uri degradam. Na API 26–28 downloads com cookie e blob/data devolvem
   null (falha suave); downloads anónimos via DownloadManager intactos.
4. `app/build.gradle.kts` — versionCode 73.

## Auditoria API 27+ (app/src/main + core/src/main)
Verificado e já guardado/correcto: fitInsetsTypes/currentWindowMetrics/
WindowInsets.Type (R+), takeScreenshot/windowsOnAllDisplays (R+),
startForeground com tipo (29+/34+), RoleManager (29+), setIdentifier (29+),
longVersionCode (28+, incl. DjangoChannelServer), RELATIVE_PATH/IS_PENDING
em QrImage (29+), RenderEffect/RuntimeShader (@RequiresApi 33),
registerReceiver 3-arg (33+), getParcelableExtra tipado (33+),
canScheduleExactAlarms (31+), NotificationChannel (26 ok),
ShortcutManager/requestPinShortcut (25/26 ok), autofillHints (26 ok),
WindowInsetsControllerCompat/WindowCompat/enableEdgeToEdge (AndroidX).
Sem ocorrências: VibrationEffect/VibratorManager, PictureInPicture,
BiometricPrompt, DisplayCutout/isRound/safeInset, MagnificationController.
Permissões POST_NOTIFICATIONS/BLUETOOTH_CONNECT/SCHEDULE_EXACT_ALARM no
manifesto são inofensivas em API antiga (constantes inline).

## Patch
`DJANGO-MIKA-2-V73.patch` (9.568 bytes), verificado com `git apply` sobre
snapshot v72, idêntico ficheiro a ficheiro. Compilar na tarefa Manus
existente aplicando só este patch (upload Free esgotado: usar link Drive
público do patch, como na v72).

## Blocos <3000 chars para o Manus (se o link falhar)
Bloco 1: «v73: versionCode 73. Em OverlayHost.open, envolver todo o corpo em
try/catch Throwable devolvendo null com MikaLog.w e owners.destroy(); e o
campo layoutInDisplayCutoutMode só dentro de if SDK_INT>=28 (ALWAYS só >=30,
senão SHORT_EDGES).»
Bloco 2: «Em PocketGuardManager.showGuard: >=30 fitInsets+ALWAYS, 28–29
SHORT_EDGES, <28 não tocar no campo; catch Throwable em vez de
RuntimeException.»
Bloco 3: «Em AuthenticatedBrowserDownloads: collection nullable, só
MediaStore.Downloads se SDK_INT>=29; cleanInterrupted/list/create/uri
degradam com null/emptyList/Uri.EMPTY quando collection é null; import
android.os.Build.»

## Riscos / teste no Honor
Não compilado. Testar: abrir Teach (crash original), capsule/overlay,
pocket guard, lista de downloads do browser. Na API 26 o overlay já não
tenta desenhar no cutout (campo inexistente) — comportamento normal do
Android 8, sem perda de função.
