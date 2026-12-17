# Auditoria P0 — Mika Legacy (Android 8 / API 26–27)

Auditoria só de leitura (grep + leitura de código), 2026-12-16 ~14:40–14:45 UTC.
Nenhum código foi alterado por esta auditoria; o único ficheiro escrito é este.

## Snapshot e método (importante: há implementação em paralelo)

- **Baseline auditada:** HEAD `63f9853b4378e69a764088d16f0f0ae0c708ac7e`
  (v0.1.65, versionCode 66) **+ entrada Codex** (ficheiros `settings/*`,
  `core/.../oauth/CodexAuth.kt` — sem `SDK_INT` nem APIs Android novas;
  é HTTPS/JVM, não é bloqueador Legacy).
- Contagens de guardas foram feitas com `git grep HEAD` para serem estáveis
  enquanto outro agente implementa compatibilidade na mesma árvore.
- **Alterações paralelas observadas durante a auditoria** (não fazem parte da
  baseline; citadas só para não as confundir com guardas pré-existentes):
  `app/build.gradle.kts` minSdk 29→26 + `isCoreLibraryDesugaringEnabled`,
  `gradle/libs.versions.toml` desugar_jdk_libs 2.1.4, manifest
  `WRITE_EXTERNAL_STORAGE maxSdkVersion=28`, `assistant/AssistantRole.kt`
  guarda `SDK_INT < Q`, novo `compat/LegacyCompat.kt` (router de capacidades),
  `COMPILAR-LEGACY-MANUS.md`. Às 14:43 UTC eram só estas (além do Codex);
  podem ter avançado depois — **reconfirmar antes de agir sobre esta matriz**.
- Lidos antes: `ANDROID-8.md`, `ANALISE-MIKA.md`. Esta auditoria corrige/
  afina 5 pontos deles (ver §9).
- Níveis de API citados são os da plataforma Android; onde o nível ou o
  comportamento em EMUI/Honor não é verificável no código, está marcado
  **(incerto — verificar no aparelho)**. Não houve compilação nem aparelho.

## 1. Veredicto P0 (o que parte primeiro no Android 8)

1. **O ajudante shell está desligado por desenho abaixo de API 31**, não só
   por falta de depuração sem fio: `BuiltinShellManager.MIN_SDK =
   Build.VERSION_CODES.S`, `start()` retorna se `SDK_INT < MIN_SDK` e
   `paired()` idem. Root, Shizuku e ADB TCP/IP local — que **já existem**
   (ver §5) — ficam atrás desse mesmo gate porque o motor só arranca em
   `start()`.
2. **Mesmo ligando o motor, a entrega do Binder falha abaixo de API 31**:
   `HelperProcess.deliver()` retorna `Outcome.Failed` se `SDK_INT < S`
   («handoff needs Android 12+»), porque usa
   `IContentProvider.call(AttributionSource, …)` (API 31). É o bloqueador
   duro nº 1 do provider shell Legacy; precisa de ramo antigo (plano §10.3).
3. **O ecrã virtual de fundo não é só «API 30+»**: criar o display e
   `ActivityOptions.setLaunchDisplayId` são API 19/26, mas o código do
   ajudante assume APIs escondidas da era API 29–30
   (`android.app.ActivityTaskManager`, `android.app.TaskInfo`,
   `startActivityAsUser` de 12 parâmetros, `WindowContainerTransaction`
   API 30) e a leitura/gesto por acessibilidade noutro display é API 30
   (já guardada → devolve vazio/`false`). Sem trabalho dedicado, no
   Android 8 o display pode até nascer, mas lançar/ler/tocar nele não
   está demonstrado (plano/teste §10.4).
4. **Crashes directos (sem guarda) em caminhos normais**, mesmo com
   minSdk 26 e desugaring:
   - `Intent.setIdentifier` (API 29) em `MiniAppActivity.intent()` e
     `TaskService.openAppIntent()` (com threadId) → `NoSuchMethodError`.
   - `Service.startForeground(id, notif, type)` de 3 argumentos (API 29)
     sem guarda em `SandboxForeground.onStartCommand()` (tipo
     `FOREGROUND_SERVICE_TYPE_DATA_SYNC`).
   - Exportadores MediaStore API 29 sem guarda (10 ficheiros com
     `RELATIVE_PATH`, 4 com `MediaStore.Downloads`): guardar imagem/
     áudio/vídeo/ficheiro em Download/Mika falha no API 26 (a limpeza de
     arranque `cleanPending()` está em `runCatching`, não crasha o arranque).
5. **Chamadas autónomas estão gated a API 31** em
   `CallTelecomAccess.supported` (`SDK_INT >= 31`), e o registo companion
   (`cmd telecom add-or-remove-call-companion-app`,
   `MANAGE_ONGOING_CALLS`) é da era API 31. O `MikaInCallService` em si é
   API 23, mas sem ser discador padrão nem companion o sistema não o liga
   às chamadas (plano §10.5).
6. **Captura do ecrã principal**: `takeScreenshot` (API 30) está bem
   guardado (devolve `MainShot.Failed`), mas **não existe provider
   MediaProjection de ecrã** — `MediaProjection` só aparece para áudio do
   sistema no shell (`ShellSystemAudio`). Sem provider novo, o Legacy
   perde a visão do ecrã principal (fica árvore de acessibilidade +
   screenshot que o sistema entrega à sessão do assistente, §7).
7. **Assistente**: ao contrário do que `ANDROID-8.md` sugere,
   **VoiceInteractionService já existe completo** (serviço, sessão,
   RecognitionService placeholder, `MikaAssistActivity`, painel com
   `onHandleAssist`/`onHandleScreenshot`). Só a detecção «é o assistente
   padrão?» via `RoleManager` (API 29) e o `setByShell` via `cmd role`
   não servem no Android 8 (plano §10.2, esforço pequeno).

## 2. Contagens reais de guardas (HEAD, `app/src/main`)

| Medida | Valor |
|---|---|
| Ficheiros `.kt`/`.java` em `app/src/main` | 1073 |
| Ficheiros com `SDK_INT` | 76 (7,1%) |
| Ocorrências de `SDK_INT` | 126 |
| Comparações `SDK_INT >=/< nível` | 107 |
| `@RequiresApi` | 4 ficheiros, 12 ocorrências |
| `@TargetApi` | 1 (`voice/SpeechServiceLease.kt`, R) |
| `@SuppressLint` | 26 ficheiros, 67 ocorrências |
| `Class.forName` (APIs escondidas por reflexão) | 13 ficheiros, 33 ocorrências (12 dos 44 ficheiros de `cap/phone/shell/`) |
| NewApi em `app/lint-baseline.xml` | 0 (baseline sem NewApi; lint novo ao baixar minSdk vai apontar os sem-guarda) |

Comparações por limiar: `>=29`×2, `<30`×11, `>=30`×18, `<31`×3, `>=31`×26,
`<33`×6, `>=33`×21, `<34`×4, `>=34`×11, `>=35`×2, `>=36`×3.
Ou seja: as guardas existentes protegem sobretudo funções API 30–36
**assumindo minSdk 29**; quase nada protege o intervalo 26–28, que é
exactamente o Legacy. Ficheiros com `SDK_INT` por área: `cap` 31,
`calls` 9, `task` 7, `ui`/`voice` 4 cada, resto ≤2.

Configuração baseline: `compileSdk 36`, `targetSdk 35`, `minSdk 29`,
Java/Kotlin 17, **sem** `coreLibraryDesugaring` (o agente paralelo já o
adicionou). `core` é Kotlin/JVM puro (673 ficheiros main, 0 `SDK_INT`).
`java.time` é usado em 75 ficheiros (API 26, serve no Android 8);
`java.nio.file` idem API 26. Sem desugaring, APIs Java pós-26 vindas de
bibliotecas são risco de runtime **(incerto sem compilar/testar)**.

## 3. Matriz P0

Esforço: **P** pequeno (guarda/ramo local), **M** médio (provider/fluxo
novo ou vários ficheiros), **G** grande (subsistema/redesenho + teste em
aparelho). «Guarda actual» refere-se à baseline HEAD+Codex.

| Ficheiro / classe | API problemática (nível) | Guarda actual | Alternativa Legacy | Esforço | Risco |
|---|---|---|---|---|---|
| `cap/phone/setup/BuiltinShellManager` (`MIN_SDK=S`, `start()`, `paired()`) | Gate próprio API 31; depuração sem fio/emparelhamento API 30 | Sim (desliga tudo <31) | Separar gates: wireless ≥30/31; localPort/root/Shizuku ≥26 (§10.3) | M | Alto (segurança/setup) |
| `cap/phone/shell/HelperProcess.deliver()` | `IContentProvider.call(AttributionSource,…)` API 31 | Sim (falha limpa <31) | Ramo antigo `call(String,String,String,Bundle)` por reflexão, mesmos checks nonce/uid/pid/APK/cert | M | Alto (é a fronteira de confiança) |
| `cap/phone/shell/ShellContext` | `getAttributionSource()`/`AttributionSource` API 31 (override `@RequiresApi(S)`) | Parcial (anotação; classe carrega?) | Isolar override em classe ≥31 ou remover no Legacy; verificar carregamento da classe no API 26 **(incerto)** | P | Médio |
| `cap/phone/shell/adb/AndroidAdb.exporter` | `SSLSockets.exportKeyingMaterial` API 31 (só pairing TLS wireless) | Sim (lança <31) | Não é preciso no caminho legacy RSA (`AdbConnection.legacyAuth` não usa TLS/exporter) | P | Baixo |
| `cap/phone/shell/ShellService` (`taskManager`, `TASK_INFO`, `WCT`) | `ActivityTaskManager`/`TaskInfo` escondidos era API 29; `WindowContainerTransaction` API 30 | Não (lazy `Class.forName` lança ao usar; `transact()` apanha e devolve `false`) | Camada de tarefas antiga (`IActivityManager`/`RunningTaskInfo`/`StackInfo`) ou `am`/`dumpsys` parsing; WCT sem equivalente directo | G | Alto |
| `cap/phone/shell/ShellLaunchOps` | `startActivityAsUser` 12 params (era ≥29); `setLaunchDisplayId` API 26 OK; fallback `am start --display` | Parcial (fallback `am` em `start()`) | Assinatura antiga por reflexão + `am start --display` como caminho principal Legacy; testar Honor 9 (§10.4) | M–G | Alto |
| `cap/phone/shell/ShellDisplayOps.createVirtualDisplay` | `createVirtualDisplay` API 19 OK; flags trusted/own-group ≥33, own-focus ≥34 já por `displayFlags(sdk,…)`; `setWindowingMode`/`setDisplayImePolicy` escondidos | Sim p/ flags; reflexão com fallback `wm`/log | Flags base já são o caminho <33; aceitar sem own-focus (foco partilhado) | P | Médio (foco/IME EMUI) |
| `cap/phone/display/AgentDisplay` + `LazyDisplay` | ImageReader/Surface API 19+; depende de `shell.createDisplay` | N/A (sem API nova própria) | Reutilizar tal e qual se o shell Legacy criar o display | P | Médio |
| `cap/phone/a11y/ScreenAccessibility.windowsOn/gesture/displayOf` | `windowsOnAllDisplays` API 30; `GestureDescription.Builder.setDisplayId` API 30; `AccessibilityEvent.displayId` API 33 | Sim (main-only <30; gesto noutro display → `false`) | Ecrã principal completo; noutro display só via shell inject + frame do ImageReader (sem árvore) | M | Alto p/ VD; Baixo p/ main |
| `cap/phone/a11y/ScreenAccessibility.screenshotOnce` | `takeScreenshot` API 30; `ScreenshotResult`/`wrapHardwareBuffer` API 29–30; `mainExecutor` API 28 | Sim (`<R` → `Failed`) | Provider MediaProjection novo (§10.1) | M | Médio |
| `cap/web/WebHost` | VD privado flags=0 API 19; `Presentation` API 17; `createWindowContext` API 30 | Sim (`addWindow` retorna null <30; Presentation primeiro) | Provavelmente funciona no 8; validar Presentation em VD privado no EMUI **(incerto)** | P | Médio |
| `calls/CallTelecomAccess` | Gate API 31; `hasManageOngoingCallsPermission` API 31; companion/`MANAGE_ONGOING_CALLS` era 31 | Sim (`supported=false` <31) | Sem companion: discador padrão (G) ou só observar/agir limitado (§10.5) | G | Alto |
| `calls/MikaInCallService` | `InCallService`/`Call`/`setMuted` API 23; `onMuteStateChanged` API 34 (override) | Parcial (mute legacy via `onCallAudioStateChanged` já tratado) | Reutilizar se o sistema o ligar; override 34 nunca chamado no 8 | P | Médio |
| `cap/phone/shell/ShellCallAudio` | Redirecção PSTN API 33 (check explícito); áudio directo telephony RX/TX + permissões shell | Sim p/ redirect | Só modo directo, se o Honor expuser devices telephony **(incerto)** | M | Alto |
| `assistant/AssistantRole.held/command` | `RoleManager` API 29; `cmd role` era ≥29 | Não na baseline (`runCatching` apanha `Throwable` → `false`; paralelo já guardou) | Detectar via `Settings.Secure` voice_interaction_service/assistant; set via settings shell (§10.2) | P | Médio (EMUI) |
| `assist/*` + `assistant/AssistantSession` | VoiceInteraction API 21; `onHandleAssist/Screenshot` API 21+ | N/A | Já é o caminho Legacy; só falta detecção/UI | P | Médio |
| `miniapp/MiniAppActivity.intent`, `task/TaskService.openAppIntent` | `Intent.setIdentifier` API 29 | **Não** | Guardar `>=29`; no Legacy distinguir só por data/extra (miniapp já usa data) | P | Baixo (crash certo sem guarda) |
| `cap/sandbox/SandboxForeground` | `startForeground(id,n,type)` API 29 | **Não** (outros sítios usam `enterForeground` guardado) | Usar `ServiceForeground.enterForeground` como os restantes | P | Baixo (crash certo sem guarda) |
| Exportadores: `cap/sandbox/ShareExporter`, `media/ShareFileExporter`, `media/AudioShareExporter`, `browser/AuthenticatedBrowserDownloads` | `MediaStore.Downloads` API 29 | **Não** (4 ficheiros) | Escrever directo em `Download/Mika` (armazenamento clássico + `WRITE_EXTERNAL_STORAGE` ≤28) + scan MediaStore antigo | M | Médio |
| Exportadores imagem/áudio/vídeo/QR: `cap/image/ImageExporter`, `cap/audio/AudioExporter`, `media/VideoExporter`, `about/QrImage`, `cap/phonedata/SystemAudioData`, `cap/phonedata/DeviceData` (projecção) | `RELATIVE_PATH`/`IS_PENDING`/`OWNER_PACKAGE_NAME` API 29; `QUERY_ARG_MATCH_PENDING` API 30 (7 ficheiros) | **Não** (10 ficheiros `RELATIVE_PATH`) | Colunas antigas `DATA`/`DISPLAY_NAME` + caminho público clássico; `cleanPending` no-op <29 | M | Médio |
| `cap/phonedata/PhoneDataSupport.Access` | `ACCESS_BACKGROUND_LOCATION` API 29 no grupo Location; grupo Health API 34; appop `MANAGE_EXTERNAL_STORAGE` API 30 | Parcial (Media já ramifica ≥33/<33) | Grupos por SDK: Location sem background <29, Health vazio <34; senão `ensure()` devolve `false` para sempre | P | Médio (falso «sem permissão») |
| `cap/phonedata/HealthData` | Health Connect sistema API 34 | Sim (`<34` → `health_unavailable`, `@RequiresApi(34)`) | Sem alternativa (app de saúde via UI) | P | Baixo |
| `voice/SystemSpeech` | `createOnDeviceSpeechRecognizer`/`isOnDeviceRecognitionAvailable` API 31 | Sim (≥S + `runCatching`) | Reconhecimento do sistema (online) ou sherpa offline arm64 | P | Baixo |
| `cap/phone/shell/ShellSystemAudio` | `AudioPlaybackCaptureConfiguration` API 29; `AudioRecord.Builder.setContext` API 31 guardado | Parcial (fallback `REMOTE_SUBMIX`; sem guarda API 29 no caminho playback) | No Legacy tentar só submix (shell) ou desligar captura de áudio do sistema | P | Médio |
| `cap/phone/shell/ShellClipOps.canReadClipboard` | `unsafeCheckOpNoThrow` API 29 | Parcial (`runCatching` → `false`) | <29 leitura background não é restringida da mesma forma; ramo próprio ou aceitar `false` (falso negativo) | P | Baixo |
| `settings/SystemPermissions`, `ui/MainActivity`, `calls/ui/CallDeviceReadiness` | `POST_NOTIFICATIONS` API 33 | Sim (checks `>=33` nos 3 sítios) | Notificações tradicionais; canais API 26 servem | P | Baixo |
| `task/TriggerRuntime` | `canScheduleExactAlarms` API 31; `ACTION_REQUEST_SCHEDULE_EXACT_ALARM` API 31 | Sim (`canScheduleExactly` = true <31; `setExactAndAllowWhileIdle` API 23) | Alarmes exactos livres no 8 | P | Baixo |
| `about/ui/UpdateGlassSurface`, `ui/components/Surfaces` | `RenderEffect` API 31, `RuntimeShader` API 33 | Sim (`@RequiresApi(33)`, `GlassBlurSupported >=S`, fallback opaco) | Fallback já existe | P | Baixo |
| `diag/CrashGuard` | `ApplicationExitInfo` API 30; `Application.getProcessName` API 28 | Sim (≥R; `runCatching`) | Só handler de crash próprio | P | Baixo |
| Manifest: 55 `uses-permission` | Novas: background location 29, `QUERY_ALL_PACKAGES`/`MANAGE_EXTERNAL_STORAGE` 30, exact alarm/companion/ongoing 31, `POST_NOTIFICATIONS`/`READ_MEDIA_*` 33, visual-selected/health/FGS-type-perms 34, promoted notif. ~36 **(incerto)** | N/A (desconhecidas são ignoradas na instalação) | Manter; acrescentar `WRITE_EXTERNAL_STORAGE maxSdk 28` (paralelo já fez); rever pedidos runtime por SDK | P | Baixo |
| Manifest: `foregroundServiceType` (10 serviços: 8×specialUse, 1×microphone, 1×dataSync) + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` | Atributo API 29; tipos specialUse/dataSync-perm. era 34, microphone era 30 **(níveis exactos incertos)** | Código: `enterForeground` guardado (typeSince 34/30); excepção SandboxForeground acima | No 8 atributo ignorado, FGS clássico com notificação; `startForegroundService` é API 26, serve | P | Baixo–Médio |
| Manifest: `dataExtractionRules` (31), `localeConfig` (33), `enableOnBackInvokedCallback` (33), `canTakeScreenshot` no xml de acessibilidade (30) | Atributos novos | N/A | Ignorados no 8; `fullBackupContent` antigo já existe em paralelo | P | Baixo |
| Dependências Maven (Compose BOM 2024.12.01, activity-compose 1.9.3, window 1.3.0, webkit 1.12.1, ML Kit 16.0.1, shizuku 13.1.5, haze 1.2.2, okhttp 4.12…) | minSdk de cada AAR **não visível no repo** (sem cache Gradle aqui) | N/A | Confirmar no manifest merger/lint ao compilar minSdk 26; não assumir | P (verificar) | Médio até confirmar |
| `app/libs/sherpa-onnx-2.0.3-static.aar` | **minSdk 21 declarado no AAR** (lido); só arm64 fica no APK (excludes) | Sim (`abiSupported()` por `SUPPORTED_ABIS`) | Voz offline se arm64 | P | Baixo |
| Nativos `jniLibs/arm64-v8a`: `libproot.so`, `libproot_loader.so`, `libmikarun.so` + rootfs Alpine 58 MB; Tailscale Go (`libmikats.so` gerado, go 1.27.4) | Só arm64; exec de `nativeLibraryDir` (`useLegacyPackaging=true`) | Sim (sandbox `Unsupported` se não-arm64) | Sandbox/Tailscale só arm64; Honor 9 é arm64 **(confirmar variante)** | P | Médio (RAM/desempenho) |


## 4. Dependências e bibliotecas nativas

Versões em `gradle/libs.versions.toml` (baseline): Kotlin 2.1.20,
AGP 8.7.3, Compose BOM 2024.12.01, activity-compose 1.9.3,
androidx.window 1.3.0, webkit 1.12.1, coroutines 1.10.2, okhttp 4.12.0,
serialization-json 1.7.3, protobuf-lite 4.36.2, ML Kit text-recognition
(+chinese) 16.0.1, zxing 3.5.3, shizuku api/provider 13.1.5, haze 1.2.2,
commonmark 0.30.1, jsoup 1.18.3, xz 1.10, commons-compress 1.28.0,
snakeyaml-engine 2.10.

- **minSdk das dependências Maven: não visível no repositório.** Não há
  cache Gradle/AARs locais além do sherpa para inspeccionar. A afirmação
  de `ANDROID-8.md` («Compose/ML Kit/activity suportam API 21+») é
  plausível mas **não foi verificada nesta auditoria**; o manifest merger
  ao compilar com minSdk 26 é a prova (falha se algum AAR exigir >26).
  Atenção especial a haze, window e webkit (menos óbvios).
- **sherpa-onnx 2.0.3 (AAR local, 40 MB): minSdk 21** lido do
  `AndroidManifest.xml` dentro do AAR. Traz 4 ABIs; o build exclui
  sherpa/onnxruntime de armeabi-v7a/x86/x86_64, fica arm64-v8a.
  `SherpaOnnxBackend.abiSupported()` guarda por ABI.
- **Sandbox**: `libproot.so`/`libmikarun.so` são ELF aarch64 PIE
  (interpreter `/system/bin/linker64`), `libproot_loader.so` estático;
  rootfs `assets/runtime/rootfs.tar.xz` 58 MB. Só arm64, com estado
  `Unsupported` explícito (`SandboxState`, `RootfsInstaller`).
  `useLegacyPackaging=true` já está posto (executar de
  `nativeLibraryDir`); no Android 8 as restrições W^X são menores que
  nas versões novas, mas **execução real no Honor 9 está por provar**.
- **Tailscale**: binário Go compilado no build para arm64
  (`companions/tailscale`, go 1.27.4 no `go.mod`); sem arm64, só gateway
  próprio (`McpRuntime`). Se o Go/toolchain gerar binário que exija
  kernel/libc mais novos **(incerto)**, degrada essa via, não o app.
- **WebView**: uso disciplinado de `WebViewFeature.isFeatureSupported`
  (5 ficheiros, 11 checks: document-start script, proxy override,
  multi-profile, user-agent metadata, requested-with allowlist) — em
  WebView antiga do EMUI essas funções desligam em vez de crashar.
  A versão de WebView/Chrome do Honor 9 concreto é **incerta** e decide
  quanto da web em fundo funciona.

## 5. Shell / ajudante privilegiado (o coração do Legacy)

### O que já existe (mais do que `ANDROID-8.md` dizia)

O motor é `core/.../device/shell/BuiltinShellEngine` com interface de
plataforma `BuiltinShellPlatform`; a implementação Android é
`BuiltinShellManager.AndroidPlatform`. Vias de arranque já implementadas:

1. **Depuração sem fio com emparelhamento** (API 30+; na prática gate
   API 31): pairing TLS (`AdbPairing`, exporter API 31), descoberta mDNS
   (`NsdAdbServiceFinder`), scan de portas locais, auto-on via
   `Settings.Global adb_wifi_enabled` (`DeveloperSettings`,
   `WirelessDebuggingAutoOn`), recuperação no boot.
2. **ADB TCP/IP local clássico — já existe inteiro**: porta
   `AdbConnectPort.TCPIP_PORT = 5555`, autenticação RSA antiga
   (`AdbConnection.legacyAuth`, sem TLS/exporter), `authorizeLocalPort()`
   oferece a chave (`offerKey=true` → diálogo «Permitir depuração USB?»),
   `launchHelperViaLocalPort()`, estado persistido `localPortAuthorized`,
   `HelperRestart.LocalPort`, e o script USB (`HelperHandoff.usbScript`)
   faz `adb tcpip 5555` antes de arrancar o ajudante. Ou seja, o provider
   pedido para «fora desta fase» **não precisa de ser inventado**; precisa
   de ser desbloqueado abaixo de API 31 e testado.
3. **Root/su — já existe**: `RootShell` (procura `su` no PATH, pergunta
   uid 0/2000), `RootControl` (dois interruptores), arranque
   `su 2000 -c …` com o mesmo handoff/nonce/cert (`launchHelperAsRoot`),
   e o ajudante que nasce root desce para shell (`HelperProcess.
   relaunchAsShell`, `HelperHandoff.mustDropRoot`).
4. **Shizuku — já existe**: dependências api+provider 13.1.5, provider no
   manifest (`rikka.shizuku.ShizukuProvider`), `ShizukuController`
   (instalado/a correr/autorizado, `bindUserService`),
   `ShizukuShellUserService` delega para o mesmo `ShellService`,
   `HelperHub.attachShizuku` aceita uid 2000 ou 0; em modo root do
   Shizuku tenta trocar para ajudante shell (`startShellHelper`).
   18 ficheiros referem Shizuku (132 ocorrências). **Incerto:** versão
   mínima de Android do Shizuku 13.1.5 e se o serviço Shizuku arranca no
   Honor 9/EMUI sem PC a cada boot (no Android 8, Shizuku clássico
   precisa de ADB/root para arrancar).
5. **USB a partir de computador**: script gerado (`UsbStartScript`,
   `HelperHandoff.command/usbScript`), ajudante aceite sem pairing,
   `usbStarted` persistido.

O ajudante em si: processo `app_process` com identidade shell (uid 2000),
`HelperMain` → `HelperProcess` → `ShellService` (AIDL `IMikaShell`,
~70 métodos: display, launch, inject, clipboard, áudio, ficheiros,
chamadas…). Handoff por `HelperHandoffProvider` (exported, permissão
`INTERACT_ACROSS_USERS_FULL`) com nonce de uso único, verificação de
uid/pid auto-reportados vs chamador, caminho do APK e pin de certificado
(`HelperHub.offer` + `HelperHandoff.check`). **Este desenho de confiança
deve manter-se intacto no ramo Legacy.**

### Bloqueadores Legacy no shell

- Gate `MIN_SDK=31` em `BuiltinShellManager.start()/paired()` (acima).
  Efeito colateral: `root.refresh()`, `shizuku.start()`, observer de
  wireless e callback Wi-Fi também nunca correm <31.
- Handoff API 31 (`HelperProcess.deliver`, acima). É o único sítio com
  `AttributionSource` além de `ShellContext`.
- APIs escondidas era 29–34 dentro do `ShellService` e satélites
  (44 ficheiros em `cap/phone/shell/`): `ActivityTaskManager`/`TaskInfo`
  (29), `WindowContainerTransaction` (30, apanhado → `false`),
  `DisplayManagerGlobal.getDisplayInfo/displayGroupId`,
  `WindowManagerGlobal.setWindowingMode/setDisplayImePolicy/
  freezeDisplayRotation`, `IPowerManager.userActivity/wakeUpWithDisplayId`
  (com fallback registado em log), `InputManagerGlobal` (34, com fallback
  `InputManager`), inject dirigido por uid (33, com fallback não-dirigido
  e `input -d …` — **incerto se `input -d` existe no API 26**; a flag de
  display do comando `input` é da era multi-display posterior, verificar).
- `ShellContext.create()` constrói `ActivityThread` por reflexão
  (adaptado do scrcpy); o ramo `ConfigurationController` já é `>=S`.
  Se isto sobe no EMUI/Android 8 é **incerto** e é teste nº 1 do provider.
- Comandos shell assumem ferramentas modernas (`cmd role`,
  `cmd telecom …`, `cmd appops`, `am display move-stack`,
  `wm set-display-windowing-mode`): vários não existem no Android 8
  (`cmd` existe desde API 24 mas subcomandos variam). Cada um precisa de
  fallback ou de ser desligado por SDK; hoje alguns falham com log,
  outros propagam falha de função.

## 6. Ecrã virtual actual (AgentDisplay / LazyDisplay / ShellDisplayOps / WebHost)

- **`AgentDisplay`** (app): `ImageReader` RGBA no processo do Mika,
  frames ≤10 fps (30 em interactivo), `latestFramePng/Bitmap` para
  visão/OCR, resize mantendo displayId. Não usa APIs novas próprias;
  quem cria o display é o shell: `shell.createDisplay(surface,…)`.
- **`LazyDisplay`**: genérico, cria na primeira utilização, mutex;
  sem Android. Reutilizável.
- **`ShellDisplayOps.createVirtualDisplay`** (shell): 
  `displayManager.createVirtualDisplay("mika-agent",…,flags)` com
  `ShellService.displayFlags(sdk, trusted)`: base
  `PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|
  DESTROY_CONTENT_ON_REMOVAL` em todas as versões;
  `TOUCH_FEEDBACK_DISABLED|TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED`
  só ≥33 trusted; `OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED` só ≥34 trusted.
  Retry sem trusted em `SecurityException` já existe. Depois:
  `setFullscreenWindowingMode` (reflexão + fallback `wm`),
  `setImePolicy` (reflexão, falha só loga), orientation watch só ≥34,
  keep-awake por display-group quando aplicável.
  **Leitura Legacy:** no API 26 o display nasceria com flags base e
  **sem foco próprio** — lançar app lá pode roubar foco ao ecrã
  principal (o próprio `AndroidSelfCheck` já classifica <34 como
  `partial`/Advice.FocusShared). É degradação conhecida, não crash.
- **Lançar/mover tarefas**: `ShellLaunchOps` via
  `IActivityTaskManager.startActivityAsUser` (12 params) +
  `ActivityOptions.setLaunchDisplayId(displayId)` (API 26 — existe no
  Android 8), fallback `am start --display <id> -n <componente>`;
  `moveTask` via `moveRootTaskToDisplay` + fallback
  `am display move-stack`; fim de tarefa (`finishDisplay`) usa
  WindowContainerTransaction hide/reorder (API 30) — no Legacy esse
  caminho devolve `false` e as apps ou fecham com o display
  (`DESTROY_CONTENT_ON_REMOVAL`) ou ficam onde estão: comportamento a
  redesenhar/decidir, não assumir.
- **Ler/agir no display**: árvore de acessibilidade de outro display e
  gestos dirigidos são API 30 e estão guardados para «só ecrã
  principal». No Legacy, dentro do VD só restaria: frame do ImageReader
  (visão/OCR) + inject de input pelo shell
  (`InputEvent.setDisplayId` escondido + `injectInputEvent`, exige
  `INJECT_EVENTS` do shell) + comandos. Sem árvore, o agente fica
  «cego» estruturalmente nesse display — é a maior perda funcional,
  maior que a criação do display em si.
- **`WebHost`** (web em fundo): VD **privado** do próprio app
  (flags=0, sem shell), `Presentation` primeiro, janela
  `TYPE_PRIVATE_PRESENTATION` só ≥30 (guardado), detached como último
  recurso. É o pedaço de «fundo» com melhor hipótese no Android 8,
  porque não depende de shell nem de acessibilidade multi-display.
  Validar no EMUI: Presentation sobre VD privado e WebView a renderizar
  sem estar no ecrã principal **(incerto)**.
- **SelfCheck já existe** e é o instrumento certo para o teste:
  `AndroidSelfCheck` cria `AgentDisplay`, abre `SelfCheckTargetActivity`
  e Definições no VD, lê árvore, toca, escreve, volta, verifica frame
  não-branco e foco partilhado. No Legacy ele próprio depende de
  `topTaskId/packageOfTask` do shell (era TaskInfo) — pode falhar a
  medir mesmo se o display funcionar; o plano §10.4 prevê medições
  externas (`dumpsys`) em paralelo.

## 7. Captura de ecrã, acessibilidade, voz/assistente

- **Acessibilidade ecrã principal**: serviço `MikaAccessibilityService`
  → `ScreenAccessibility`; config xml com `canPerformGestures`,
  `canRetrieveWindowContent`, `flagRetrieveInteractiveWindows`,
  `flagReportViewIds`, `flagIncludeNotImportantViews` (tudo antigo) e
  `canTakeScreenshot=true` (atributo API 30, ignorado no 8).
  `dispatchGesture` API 24, `getWindows` API 21, eventos com fallback
  pré-30 já escritos (`windowsOn`, `displayOf`, cópia de evento
  `obtain` <30). Overlay da cápsula usa `TYPE_ACCESSIBILITY_OVERLAY`
  (API 22), sem `SYSTEM_ALERT_WINDOW` no manifest. **Este é o modo
  Legacy principal e está bem posicionado.**
- **Screenshot main**: guardado (acima); consumidores recebem
  `MainShot.Failed` — verificar que a UI/cápsula degrada com mensagem e
  não em loop de retries **(não verificado nesta auditoria)**.
- **MediaProjection**: só áudio do sistema no shell; **não há**
  `createScreenCaptureIntent`, `getMediaProjection`, serviço FGS tipo
  mediaProjection nem fluxo de consentimento no código. Provider novo
  desenhado em §10.1.
- **VoiceInteractionService já existe**: manifest regista
  `.assist.MikaVoiceInteractionService` (BIND_VOICE_INTERACTION,
  `res/xml/voice_interaction.xml`: session+recognition,
  supportsAssist=true, keyguard=false), `.assist.MikaVoiceSessionService`,
  `.assist.MikaRecognitionService` (placeholder que devolve
  `ERROR_CLIENT`), `.assist.MikaAssistActivity` (ASSIST/VOICE_COMMAND).
  `AssistantSession` (Compose) trata `onHandleAssist(AssistState)` e
  `onHandleScreenshot(Bitmap)` — ou seja, **o sistema entrega estrutura
  e screenshot do ecrã ao assistente mesmo no Android 8** (API 21+),
  uma via de «ver este ecrã» que não depende de takeScreenshot nem de
  MediaProjection. Falta só: detecção de «é o padrão» sem RoleManager,
  `setByShell` sem `cmd role`, e prova no EMUI (gestos/assistente
  reservado são **incertos**).
- **Voz**: on-device recognizer API 31 guardado; resto é
  `SpeechRecognizer` clássico + sherpa offline + TTS do sistema.
  `SpeechServiceLease` tem `@TargetApi(R)` num sítio — rever esse ramo
  ao baixar minSdk **(não detalhado nesta auditoria)**.

## 8. Chamadas, manifest/FGS, armazenamento

### Chamadas

- `MikaInCallService`: companion sem UI (`IN_CALL_SERVICE_UI=false`),
  callbacks `Call.Callback`, mute moderno (34) + legacy
  (`onCallAudioStateChanged`). Base API 23 reutilizável.
- `CallTelecomAccess`: gate API 31 + user 0 + feature telephony;
  prepara companion via shell (`cmd appops set … MANAGE_ONGOING_CALLS`,
  `cmd telecom add-or-remove-call-companion-app <pkg> 1`), com journal/
  rollback cuidadosos. Nada disto existe no Android 8.
- Controlo: `Call.answer/reject/disconnect` (API 23) em
  `CallControlOps/CallWorkRun`; marcar via `TelecomManager.placeCall`
  (API 23, `CALL_PHONE` no manifest). **Não há** `ANSWER_PHONE_CALLS`
  no manifest nem uso de `TelecomManager.acceptRingingCall/endCall`
  (API 26) — via alternativa Legacy por desenhar (§10.5).
- Áudio: `ShellCallAudio` directo (devices telephony RX/TX, permissões
  shell `CAPTURE_AUDIO_OUTPUT`/`MODIFY_PHONE_STATE`) ou redirecção PSTN
  API 33 (guardada). No Honor 9, exposição de devices telephony ao
  shell é **incerta**; sem áudio bidireccional não há chamada IA, só
  controlo.
- Standby: `CallStandbyService` FGS specialUse + `CallStandbyRecoveryJob`
  (JobScheduler antigo); notificação de chamada com
  `setForegroundServiceBehavior` guardado ≥31.

### Manifest e foreground services

- 55 permissões, 18 serviços, 11 activities (+1 alias), 8 providers,
  6 receivers, 15 componentes `exported=true` (contagem HEAD).
  Permissões/componentes novos são ignorados pelo Android 8 na
  instalação; o risco está no código que os pede/assume (matriz).
- FGS: 10 serviços com `foregroundServiceType`; arranque por
  `startForegroundService` (API 26) em task/channel/mcp/sandbox/
  voicecall/chatgpt-signin/standby. Promoção centralizada em
  `ServiceForeground.enterForeground` com `typeSince` (34 specialUse,
  30 microphone) — **excepto** `SandboxForeground` (crash, matriz) e
  `TaskNotifications.startInForeground` (guardado ≥34, ok).
  No Android 8 não há tipos nem restrições de arranque em fundo da era
  31+; há, sim, gestão agressiva de bateria do EMUI **(incerto)** —
  FGS + isenção de bateria passam a ser o mecanismo de sobrevivência.
- Notificações: canais API 26 (8 ficheiros criam canais),
  `POST_NOTIFICATIONS` guardado; `areNotificationsEnabled` API 24.
- Boot: `BootRestoreReceiver` (BOOT_COMPLETED/MY_PACKAGE_REPLACED/
  TIME_SET/…/exact-alarm-state) — o último action é API 31, ignorado
  no 8; resto antigo.

### Armazenamento

- Privado do app (filesDir/cacheDir/externalFilesDir): sem problema.
- Público via MediaStore scoped (API 29): **sem guarda** nos
  exportadores (matriz) — é o maior bloco de falhas funcionais
  «silenciosas» do Legacy (guardar em Download/Mika, galeria, música).
  No Android 8 o caminho certo é o clássico: caminho público +
  `WRITE_EXTERNAL_STORAGE` (maxSdk 28) + insert MediaStore com `DATA`.
- Leitura de media: já ramifica (`AttachSources`, `Access.Media`:
  ≥33 READ_MEDIA_*, <33 READ_EXTERNAL_STORAGE; manifest já tem
  `READ_EXTERNAL_STORAGE maxSdkVersion=32`).
- `MANAGE_EXTERNAL_STORAGE` só aparece como appop no grupo Media e no
  manifest; sem `isExternalStorageManager`/intent de gestão no código —
  no Legacy esse appop simplesmente falha (comando shell), sem crash.
- Pastas concedidas (SAF/DocumentsContract, API 19+): `GrantedFolderFiles`
  usa `Environment.getExternalStorageDirectory()` para primary — no
  Android 8 isso é o caminho real, até mais simples que scoped storage.
- Backup: `fullBackupContent` (antigo) + `dataExtractionRules` (31)
  em paralelo com a mesma lista de exclusões — correcto para Legacy.

## 9. Correcções a `ANDROID-8.md` / `ANALISE-MIKA.md`

1. «Papel de assistente: há alternativa antiga (VoiceInteractionService),
   mas é outra implementação» → **já está implementado** (§7); falta
   detecção/set sem RoleManager.
2. «Ajudante: restaria ADB clássico ou root, que o código também suporta
   como alternativa» → suporta **e já tem provider completo** de ADB
   TCP/IP local 5555 com autorização RSA, root e Shizuku; o bloqueio é o
   gate API 31 + handoff API 31 (§5).
3. «Captura de ecrã: sem ela perde a visão» → verdade para
   takeScreenshot, mas há duas vias por explorar no 8: screenshot
   entregue à sessão do assistente (já ligado) e MediaProjection
   (não existe, desenhar §10.1).
4. «Ecrã virtual: lançar/controlar é Android 11+» → criar display
   (19) e `setLaunchDisplayId` (26) existem no 8; o que é 29/30+ é a
   maquinaria escondida de tarefas e a acessibilidade multi-display.
   A pergunta Legacy é empírica (Honor 9), não só de nível de API.
5. Contagem de guardas: `ANDROID-8.md` diz 83 ficheiros com `SDK_INT`;
   em `app/src/main` são **76** (83 só somando androidTest: 76+7).


## 10. Planos desenhados para o que fica fora desta fase

Desenhos, não implementação. Cada um indica: objectivo, peças a
reutilizar, peças novas, sequência, critérios de aceitação e riscos.
Pressupõe a fase actual (minSdk 26 + desugaring + guardas P0 da matriz)
concluída e o app a arrancar no Android 8 em modo reduzido
(chat/Codex/voz/web/ficheiros/acessibilidade no ecrã principal).

### 10.1 Provider MediaProjection (visão do ecrã principal no Legacy)

**Objectivo:** substituir `takeScreenshot` (API 30) abaixo de API 30,
devolvendo o mesmo tipo `ScreenAccessibility.MainShot` para os
consumidores (cápsula «perguntar sobre este ecrã», OCR/visão, tarefas
no ecrã principal) não mudarem.

**Reutilizar:** `MainShot` sealed (`Ok/Secure/Failed`), `copyStridedFrame`
(stride de ImageReader, já usado em AgentDisplay/WebHost), downscale/
thumbnail existentes, `ServiceForeground.enterForeground`, canais de
notificação, regras de privacidade existentes (apps bloqueadas,
ecrãs seguros).

**Peças novas:**
1. `LegacyScreenCapture` (interface única `suspend fun capture(): MainShot`
   + `val state: StateFlow<ConsentState>`), com duas implementações
   escolhidas por SDK: ≥30 a actual; <30 MediaProjection. A escolha fica
   num só sítio (router tipo `LegacyCompat`), não espalhada.
2. Activity transparente de consentimento: 
   `MediaProjectionManager.createScreenCaptureIntent()` (API 21),
   `startActivityForResult`; guardar `resultCode`+`data` só em memória
   (nunca persistir o token). Recusa do utilizador = estado
   `Denied`, sem retry automático em loop.
3. Serviço FGS de captura: no API 26–28 FGS clássico com notificação
   visível «Mika está a ver o ecrã» + acção Parar; declarar
   `foregroundServiceType="mediaProjection"` e permissão
   `FOREGROUND_SERVICE_MEDIA_PROJECTION` para ≥29/34 (ignorados no 8).
   Arrancar o FGS **antes** de `getMediaProjection` (exigência das
   versões novas; inofensivo no 8 e mantém um só caminho).
4. Sessão: `getMediaProjection(resultCode, data)`,
   `registerCallback` (paragem pelo sistema/utilizador → estado
   `Revoked`, libertar VD/ImageReader), `createVirtualDisplay` com
   `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` para ImageReader RGBA à resolução
   do ecrã (ou reduzida, ex. lado maior ≤1280, para poupar RAM),
   `acquireLatestImage`, crop por stride, rotação tratada relendo
   métricas e recriando VD quando a orientação muda.
5. Modos: **one-shot** (consentimento → 1 frame → parar tudo) para a
   cápsula; **sessão** (consentimento uma vez, frames a pedido com
   rate-limit ≥1 s, paragem explícita/timeout de inactividade) para
   tarefas. No Android 8 o token antigo permite reutilização, mas o
   desenho deve assumir «um consentimento por sessão» para não partir
   em versões novas nem abusar da confiança.
6. Ecrãs seguros: frame preto/vazio ou callback de paragem →
   `MainShot.Secure` (mesma semântica do caminho API 30), nunca
   tentar contornar.

**Sequência:** (a) interface + one-shot atrás de flag Legacy;
(b) ligar à cápsula; (c) sessão para tarefas com timeout;
(d) telemetria local de falhas (código, sem imagem).

**Aceitação (Honor 9):** consentimento aparece e é recusável; captura
legível em app normal; app com FLAG_SECURE dá Secure/preto tratado;
rodar o telemóvel não parte a sessão; parar pela notificação revoga;
sem consentimento, nenhuma captura silenciosa; consumo de RAM medido.

**Esforço M. Riscos:** diálogo de consentimento EMUI com texto/posição
próprios **(incerto)**; indicador de gravação; utilizador confundir com
gravação de vídeo (copy clara em PT); custo de bateria se sessão ficar
aberta (timeout obrigatório).

### 10.2 VoiceInteraction (assistente padrão no Legacy)

**Objectivo:** o Mika ser seleccionável e detectável como assistente no
Android 8, com o painel/sessão que já existem.

**Já existe:** serviços, sessão Compose, `onHandleAssist/Screenshot`,
`MikaAssistActivity`, settings intent com `ACTION_VOICE_INPUT_SETTINGS`
primeiro. **Não reescrever nada disto.**

**Peças novas/ajustes:**
1. `AssistantRole.held()`: ramo <29 lê `Settings.Secure` —
   chaves candidatas `voice_interaction_service` e `assistant`
   **(verificar no aparelho quais o EMUI escreve)** — e compara o
   `ComponentName` achatado com `MikaVoiceInteractionService`.
   Ramo ≥29 mantém RoleManager. (O agente paralelo já guardou o crash;
   falta o ramo positivo Legacy, senão a UI diz sempre «não é o
   assistente» mesmo quando é.)
2. `setByShell()`: ramo <29 usa shell/root/Shizuku para
   `settings put secure voice_interaction_service <componente>` (e
   `assistant` se o aparelho o usar), depois relê `held()`; sem shell,
   abre `ACTION_VOICE_INPUT_SETTINGS` e guia o utilizador. Nunca
   prometer sucesso sem reler.
3. UI/copy Legacy: explicar onde seleccionar no EMUI (Definições ›
   Apps › Apps predefinidas › Assistente, ou equivalente — **confirmar
   no Honor 9**), gesto de invocação que o aparelho realmente usa, e
   que o screenshot da sessão só vem se o sistema o entregar.
4. Fallback honesto: se o EMUI reservar o assistente (ex. HiVoice) e
   não listar terceiros, o Mika continua acessível por cápsula/
   `ACTION_ASSIST`/atalho; registar como limitação do aparelho, não
   como bug.

**Aceitação:** Mika aparece na lista de assistentes; seleccionado,
gesto abre o painel; `held()` reflecte selecção e desselecção;
«perguntar sobre este ecrã» recebe AssistState e/ou screenshot ou
degrada com mensagem; voltar ao assistente anterior repõe tudo.

**Esforço P. Riscos:** EMUI pode esconder/forçar assistente próprio
**(incerto)**; chaves Secure variam por fabricante; gesto de power/
home pode não chegar a terceiros.

### 10.3 Provider ADB TCP/IP local / root (desbloquear o que já existe)

**Objectivo:** ajudante shell a arrancar no Android 8 sem depuração
sem fio, reutilizando motor, handoff e `ShellService` actuais.

**Reutilizar (já implementado):** `BuiltinShellEngine` e estados,
`launchHelperViaLocalPort/authorizeLocalPort` (5555, RSA legacy),
`launchHelperAsRoot` (su 2000), Shizuku, script USB com
`adb tcpip 5555`, nonce/cert/uid checks, watchdog/backoff,
`HelperRestart.LocalPort/Root/Shizuku` e copy de setup.

**Peças novas/ajustes, por ordem:**
1. **Separar gates em `BuiltinShellManager`:** `start()` deixa de
   retornar <31; em vez disso, capacidades por SDK — pairing/wireless
   só ≥30 (e exporter ≥31), localPort/root/Shizuku ≥26. `paired()`
   passa a significar só wireless. Observer de `adb_wifi_enabled` e
   auto-on só onde fizer sentido. UI de setup Legacy não mostra
   emparelhamento sem fio; mostra as 3 vias reais com pré-requisitos.
2. **Handoff Legacy em `HelperProcess.deliver()`:** ramo <31 por
   reflexão para a assinatura antiga de `IContentProvider.call`
   (candidata: `call(String callingPkg, String method, String arg,
   Bundle extras)` — **confirmar assinatura exacta no Android 8/EMUI**),
   mantendo: verificação de certificado pinado antes de entregar,
   authority/package/uid do provider, nonce, e `HelperHub.offer`
   inalterado do lado do app. Se a assinatura não existir, alternativa
   desenhada: socket local abstracto com o mesmo nonce+cert pin
   (mais trabalho, só se o provider falhar no aparelho).
3. **`ShellContext` sem AttributionSource <31:** isolar o override
   numa subclasse `@RequiresApi(31)` instanciada só ≥31, ou removê-lo
   do caminho Legacy; provar que a classe carrega e `create()` sobe
   no EMUI (ActivityThread por reflexão é o risco).
4. **Setup guiado Legacy (copy PT):** via A (recomendada se houver
   root/Shizuku): activar e autorizar uma vez. Via B (ADB TCP/IP):
   ligar USB a um PC uma vez → `adb tcpip 5555` (script já gera) →
   no telemóvel aceitar «Permitir depuração USB?» para a chave do
   Mika (`authorizeLocalPort`) → a partir daí o Mika relança o
   ajudante sozinho **até ao próximo reboot**; após reboot, repetir
   o passo USB ou usar root. Avisos obrigatórios: porta 5555 clássica
   fica exposta na rede local enquanto ligada (risco real em Wi-Fi
   partilhado), desligar depuração USB quando não usar, nunca em
   redes públicas. Via C: Shizuku (arranque dele no 8 pode precisar
   de ADB/root a cada boot — dizer isto na UI).
5. **Recuperação:** watchdog já relança; acrescentar estado Legacy
   «porta fechou (reboot?)» com instrução de um passo, em vez de
   erro genérico; `BootRestoreReceiver` não promete o impossível
   sem root.

**Aceitação (Honor 9):** cada via arranca o ajudante uid 2000,
handoff aceite só com nonce/cert correctos (teste negativo: nonce
errado é rejeitado), `runCommand` responde, matar o Mika e reabrir
reconecta, reboot degrada com instrução certa, desligar a via pára
o ajudante e revoga estado.

**Esforço M** (o provider existe; o trabalho é gates+handoff+setup+
prova). **Riscos:** Alto em segurança se a copy esconder o risco da
porta 5555; EMUI pode matar `app_process`/adbd de forma agressiva
**(incerto)**; assinatura antiga do provider por confirmar.

### 10.4 Ecrã virtual com `setLaunchDisplayId` — teste Honor 9

**Objectivo:** decidir com evidência se o «operar apps em fundo» tem
alguma forma viável no Android 8, ou se o Legacy fica definitivamente
em ecrã principal + WebHost. Não é implementar às cegas: é uma
experiência faseada com critérios de paragem.

**Pré-condições:** §10.3 a funcionar (ajudante uid 2000 estável) ou,
para a fase 0, ajudante arrancado manualmente por USB/root.

**Fase 0 — display nasce e dá frame?**
`AgentDisplay` via shell com flags base; verificar displayId >0,
frame não-branco no ImageReader, `dumpsys display` mostra o VD,
release limpa. Se falhar aqui, parar: sem VD de apps no Legacy.

**Fase 1 — lançar para lá?**
Três vias, por esta ordem, registando qual funciona:
(a) `am start --display <id> -n <SelfCheckTargetActivity>` como shell;
(b) `ActivityOptions.setLaunchDisplayId` + startActivity antigo por
reflexão (assinatura pré-29 de `IActivityManager.startActivityAsUser`
**(confirmar)**);
(c) launcher-apps antigo. Critério: `dumpsys activity activities`
mostra a tarefa no display certo **e** o frame muda para a página de
teste; ecrã principal não salta para a app (ou, se roubar foco,
medir e registar — sem own-focus é o resultado esperado).

**Fase 2 — ler e tocar?**
Sem árvore multi-display (API 30): ler só por frame+OCR/visão;
tocar por inject shell (`InputEvent.setDisplayId` escondido +
`injectInputEvent`, tap/swipe/back/texto ASCII) e, em paralelo,
testar se `input -d <id> tap …` existe no EMUI 8. Critério: tap num
botão conhecido da página de teste produz o efeito visível no frame;
back volta; texto entra num campo. Se inject cair no ecrã principal,
parar — é inaceitável operar o ecrã do utilizador sem ele ver.

**Fase 3 — ciclo de vida.**
Abrir Definições no VD, rodar, bloquear/desbloquear, matar e relançar
o Mika, `finishDisplay` sem WCT (decidir: fechar com o display vs
mover para main com `am display move-stack` se existir), IME não
aparecer no ecrã principal, app com som não ficar a tocar escondida.
Critério: nenhum estado preso (tarefa escondida invisível, foco
roubado permanente, som órfão).

**Instrumentação:** SelfCheck existente como guião, mas com medições
externas (`dumpsys display/activity/window`, logcat do ajudante)
porque `topTaskId/packageOfTask` dependem de TaskInfo (29) e podem
mentir/falhar no 8. Registar resultados por fase neste ficheiro ou
sucessor, com versão exacta do EMUI/Android do aparelho.

**Decisão à saída:** 
- Fases 0–2 passam → desenhar modo VD Legacy limitado (visão+inject,
  sem árvore, foco partilhado avisado, 1 tarefa de cada vez).
- Fase 1 ou 2 falha → Legacy sem VD de apps; investir em ecrã
  principal + MediaProjection + WebHost. Não gastar mais tempo em
  reflexão de tarefas antigas sem evidência nova.

**Esforço:** M para a experiência; G se passar e for para produto.
**Riscos:** Alto (foco, IME, tarefas presas, diferenças EMUI);
mitigação é o próprio faseamento com paragem.

### 10.5 Chamadas via InCallService no Legacy

**Objectivo:** decidir o máximo honesto no Android 8: observar,
atender/recusar, marcar, e só falar pela IA se houver áudio.

**Factos de partida:** `MikaInCallService` reutilizável (API 23);
companion/MANAGE_ONGOING_CALLS não existem; sem ser discador padrão,
o sistema não entrega chamadas ao serviço; `placeCall` existe;
`ANSWER_PHONE_CALLS`+`acceptRingingCall/endCall` são API 26 mas
**não estão no manifest nem no código**; áudio directo por shell é
incerto no Honor, redirecção PSTN é API 33.

**Opções desenhadas (escolher uma, não misturar):**
- **A. Discador padrão (completo, G):** Mika pede para ser discador
  via `TelecomManager.ACTION_CHANGE_DEFAULT_DIALER` (API 23),
  `IN_CALL_SERVICE_UI=true`, e passa a dever UI de chamada completa
  (incoming/outgoing, DTMF, altifalante, emergência nunca bloqueada).
  Só assim recebe `Call` objects no 8. Custo alto e responsabilidade
  alta (substituir o telefone do utilizador); só com decisão explícita
  do Sr. Denzel e testes de emergência/SIM dual.
- **B. Controlo sem ser discador (limitado, M):** declarar
  `ANSWER_PHONE_CALLS`, usar `acceptRingingCall()/endCall()` (API 26)
  + `placeCall`, detectar estado por `TelephonyManager`/notificações
  do discador (listener já existe) e acessibilidade no ecrã de
  chamada como último recurso. Sem `Call` objects, sem DTMF fiável,
  sem garantia EMUI. Serve para «atende/recusa/liga para X», não para
  conversa IA completa.
- **C. Só preparar e resumir (P, recomendado por defeito):** no Legacy
  desligar chamadas autónomas com copy clara; manter modelos de
  chamada, rascunhos, histórico/registo, e «ligar» abrindo o discador
  com número preenchido para o utilizador confirmar. Zero risco de
  chamada presa.

**Áudio (transversal a A/B):** probe `ShellCallAudio` em modo directo
no Honor 9 durante chamada real de teste: devices telephony RX/TX
visíveis ao shell? PCM entra/sai sem eco/feedback? Se não, conversa IA
fica fora mesmo com controlo — não prometer o que o hardware não dá.

**Aceitação mínima antes de qualquer promessa:** chamada recebida
atendida/recusada pela via escolhida, chamada feita, fim de chamada
limpa estado, ecrã bloqueado, dual-SIM (se aplicável), emergência
intacta, utilizador consegue sempre retomar o controlo manualmente.

**Esforço:** C=P, B=M, A=G. **Riscos:** Alto em A/B (telecom EMUI,
áudio, emergência); Baixo em C.

## 11. Incertezas e checklist de verificação

Não verificados nesta auditoria (sem compilação/aparelho); fechar por
esta ordem:

1. Compilar minSdk 26: manifest merger (minSdk dos AARs Maven),
   lint NewApi completo (esta matriz é grep dirigido, não substitui
   o lint), desugaring a cobrir APIs Java usadas.
2. Arrancar no Honor 9 (versão exacta Android/EMUI, ABI, RAM, WebView):
   chat+Codex, voz, web WebHost, sandbox arm64, sherpa, cápsula/
   acessibilidade ecrã principal, FGS sob gestão de bateria EMUI.
3. Crashes P0 da matriz corrigidos e retestados um a um
   (`setIdentifier`×2, `startForeground` sandbox, exportadores).
4. Shell Legacy: gates separados, handoff antigo, `ShellContext`
   carrega, vias localPort/root/Shizuku (§10.3 aceitação).
5. VD: experiência faseada §10.4 com critérios de paragem.
6. Assistente: lista/gesto/chaves Secure no EMUI (§10.2).
7. MediaProjection: consentimento/frame/secure/rotação (§10.1).
8. Chamadas: decisão A/B/C do Sr. Denzel antes de código (§10.5);
   probe de áudio directo se B/A.
9. Segurança: copy e defaults da porta 5555; permissões runtime
   pedidas no Legacy só as que existem; exportadores clássicos não
   escrevem fora de Download/Mika e afins.
10. Reconfirmar o estado do agente paralelo antes de usar esta matriz
    como lista de tarefas — parte dos P0 pode já estar corrigida.

## 12. Resumo para decisão

- O Legacy viável sem heroísmos: **chat/Codex, voz, web em fundo
  (WebHost), ficheiros, dados directos antigos, automações,
  acessibilidade + gestos no ecrã principal, assistente
  VoiceInteraction, sandbox/sherpa se arm64** — depois de corrigir os
  P0 sem guarda (matriz) e os grupos de permissões/exportadores.
- O que decide se o Legacy é «Mika a sério» ou «Automate com outro
  nome» são três provas no Honor 9, por esta ordem: **ajudante shell
  Legacy (§10.3) → VD com setLaunchDisplayId (§10.4) → áudio de
  chamada (§10.5)**. MediaProjection (§10.1) e assistente (§10.2)
  são ganhos certos de esforço P–M independentemente disso.
- Nada nesta auditoria foi compilado ou testado em aparelho; todos os
  «funciona» acima são «o código não impede, falta provar».
