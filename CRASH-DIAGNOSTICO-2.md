# Crash de arranque 2 — Django Mika 2.0 no Honor Android 8 (2026-12-17)

Sintoma repetido depois do crashfix (versionCode 68): ecrã branco ~1 s e fecha, sem erro.
Este relatório é auditoria de código sobre a árvore local (que já inclui o crashfix);
nada foi compilado nem testado em aparelho. Patch: `DJANGO-MIKA-2-DIAG.patch`
(incremental, aplicar **depois** de `DJANGO-MIKA-2-CRASHFIX.patch`; a árvore local já
contém as alterações). versionCode sobe para **69** — a árvore tinha 67 e o crashfix
entregue era 68, compilar com 67 faria a instalação por cima falhar por downgrade.

## O que a auditoria confirmou estar bem

- Compose BOM 2024.12.01 (ui 1.7.6/material3 1.3.1), activity-compose 1.9.3,
  window 1.3.0, webkit 1.12.1, ML Kit 16.0.1, OkHttp 4.12, coroutines 1.10.2,
  protobuf-lite 4.36.2, desugar_jdk_libs 2.1.4 com `isCoreLibraryDesugaringEnabled`:
  nada disto exige > API 26. Multidex nativo (minSdk 26), sem MultiDexApplication.
- Temas (`Theme.Mika`, só windowBackground), manifesto (atributos API 31/33 ignorados
  no 8), glass/Haze com fallback abaixo de API 31, guardas existentes de
  RoleManager/canScheduleExactAlarms/currentWindowMetrics/RECEIVER_NOT_EXPORTED/
  PackageInfoFlags/ImageDecoder/startForeground/setIdentifier: correctas.
- Sem `System.loadLibrary` próprio; nativos próprios são executados de
  nativeLibraryDir. Conscrypt/sqlite-jdbc são só de testes.

## Causas prováveis restantes, por probabilidade

1. **Erro de fundo a matar o processo ~1 s depois de abrir.** Vários scopes de arranque
   (`MikaApp.scope`, `CapsuleController.scope` em Main.immediate) eram
   `SupervisorJob` **sem CoroutineExceptionHandler**: qualquer excepção não tratada numa
   corrotina filha vai ao handler global e mata o processo, mesmo com a UI já a nascer —
   ecrã branco e fecha. O caso mais pesado é o `RuntimePreparer`: descompacta a sandbox
   (rootfs xz de ~58 MB) logo no arranque e só apanhava `Exception`; um
   `OutOfMemoryError`/`NoClassDefFoundError` num Honor fraco escapava e derrubava tudo.
   Idem `SandboxForeground.start` (catch Exception).
2. **Crash antes do `Application.onCreate`, invisível ao CrashGuard.** O `CrashGuard`
   só é instalado dentro do onCreate; ContentProviders correm antes. O crashfix removeu
   ML Kit/EmojiCompat/ProfileInstaller, mas ficaram `rikka.shizuku.ShizukuProvider`
   (enabled, exported), `androidx.startup.InitializationProvider` (ProcessLifecycle)
   e 7 FileProviders próprios. Um crash aí não deixa registo nenhum em `files/crash/`.
   O Shizuku nem serve no Android 8 (ajudante shell gated a API 31,
   `BuiltinShellManager.MIN_SDK = S`), por isso pode sair do arranque Legacy sem perda.
3. **Passos síncronos do `MikaApp.onCreate` sem protecção.** `StartupTimer.step` regista
   e **relança**. Estavam sem `runCatching`: app language, teach recover, net proxy
   (desencripta settings), restore wish, run recovery. Qualquer falha EMUI/API 26 num
   deles = crash antes do primeiro ecrã. Idem `SystemStatusMonitor`: o construtor lia o
   estado do sistema sincronamente (`MutableStateFlow(read())`) e o `refresh()` do
   onResume idem — uma leitura a falhar derrubava a MainActivity.
4. **Primeira composição / init síncrono da MainActivity** (`chat` lazy →
   ProviderStore/Keystore, ConversationStore, monitor, MikaRoot). Sem símbolo API 27+
   sem guarda encontrado neste caminho; se for aqui, é específico EMUI (keystore,
   WebView antiga) ou memória — o ecrã de diagnóstico passa a mostrar qual.
5. **Bug concreto fora do arranque:** `ActivitySizedDialog.kt` usava
   `android.graphics.Insets` (classe API 29) inclusive no ramo Legacy — abrir
   exportar conversa/browser de ficheiros no Android 8 rebentava com
   NoClassDefFoundError. Corrigido para `InsetsCompat`.
6. **Memória/verificação de dex** (35 dex, EMUI fraco): continua possível e só o trace
   o distingue (VerifyError/OutOfMemoryError no ecrã de diagnóstico).

## O que o patch muda (código apenas, nada removido)

- **Novo `diag/CrashScreen.kt`**: `StartupCrash.install` chamado em
  `MikaApp.attachBaseContext` (ponto mais cedo do nosso código; apanha providers).
  Em crash não tratado: grava o stack trace completo em
  `getExternalFilesDir(null)/crash-ultimo.txt` (visível em
  `Android/data/<pacote>/files/crash-ultimo.txt`, sem root) e `filesDir/crash/ultimo.txt`,
  abre `CrashActivity` (Activity simples, sem Compose, texto seleccionável) com o erro
  no ecrã, e só depois mata o processo. O `CrashGuard` existente continua a registar
  primeiro e chama este handler a seguir.
- **`BackgroundErrors.handler`**: CoroutineExceptionHandler que regista e grava
  `crash-ultimo-fundo.txt` sem matar o processo; ligado ao scope do `MikaApp` e ao da
  cápsula. Erro de fundo deixa de fechar o app.
- **RuntimePreparer**: catch `Throwable`; em API < 29 a preparação da sandbox é adiada
  6 s para não competir com o primeiro ecrã (função mantida, só mais tarde).
- **ShizukuProvider `enabled=false`** no manifesto; `MikaApp` liga-o só em API 31+.
- **Guardas `runCatching`** nos passos síncronos do onCreate listados acima e
  `SystemStatusMonitor.readSafe()` com estado mínimo de fallback.
- **ActivitySizedDialog** com `InsetsCompat`; **OverlayHost** catch `Throwable`.
- **versionCode 69**.

Riscos do patch: `CrashActivity` a abrir a partir de um processo a morrer pode falhar
em alguns OEM — nesse caso o ficheiro `crash-ultimo.txt` continua gravado.
`InsetsCompat.toInsetsCompat` exige androidx.core ≥ 1.5 (vem com activity-compose
1.9.3/core 1.13, ok). Desligar o ShizukuProvider por omissão exige o enable em API 31+
feito no onCreate; se esse enable falhar, Shizuku fica indisponível mas o app abre.

## O que precisamos do teste dele

1. Instalar **por cima** da versão actual (69 > 68; não desinstalar — queremos os dados
   e o estado que crasha). Se a instalação por cima falhar, dizer o erro exacto.
2. Abrir o app uma vez. Três resultados possíveis:
   - **Abre** (mesmo que lento): era erro de fundo/provider; dizer se chegou ao chat/login.
   - **Ecrã de erro com texto**: captura de ecrã desse texto (ou enviar
     `Android/data/<pacote>/files/crash-ultimo.txt` por gestor de ficheiros).
   - **Fecha em branco outra vez, sem ecrã de erro**: o crash é nativo ou antes do
     attachBaseContext (verificação de classe/dex, linker) — aí só logcat resolve:
     `adb logcat -b crash -d` com o Honor ligado a um PC, ou app Logcat Reader.
3. Se abrir mas fechar segundos depois: enviar também `crash-ultimo-fundo.txt` da
   mesma pasta — é o erro de fundo que antes matava o processo.

## Próxima compilação (quando ele disser)

Clone + `DJANGO-MIKA-2-CRASHFIX.patch` + `DJANGO-MIKA-2-DIAG.patch` (ou usar a árvore
local, que já tem tudo) + recompilar nativos sandbox API 26 + `assembleDebug` +
verificar prompts no APK + entregar APK primeiro. Confirmar versionCode 69 no APK.
