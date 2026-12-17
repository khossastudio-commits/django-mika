# Crash de arranque — Django Mika 2.0 no Honor Android 8

Sintoma (2026-12-17 05:27 CAT, vídeo): toca no ícone, ecrã branco ~1 segundo, volta ao launcher, sem erro.

## Causas encontradas e corrigidas no código

1. **Prompts das tools novas em falta no APK entregue** (`followup.md`, `connector.md`, `remote_device.md` + 3 antigos). `Prompts.read()` fazia `checkNotNull` → `ExceptionInInitializerError` na primeira montagem de tools. Corrigido: fallback mínimo sem crash + placeholder em falta já não crasha. Na árvore os `.md` existem — a compilação seguinte tem de os incluir; verificar com `unzip -l <apk> | grep prompts/tools/`.
2. **`libmikarun.so` com símbolo API 29** (`android_get_device_api_level@LIBC_Q`, compilado API=30). No Android 8 o linker recusa; sandbox nunca fica pronta. Corrigido no código: `build-native.sh` API=26 e leitura de `ro.build.version.sdk` via `__system_property_get`. **Os binários `.so` precisam de ser recompilados** na próxima build nativa/Manus.
3. **Providers de biblioteca antes da Application** (ML Kit initOrder=99, EmojiCompat, ProfileInstaller) — suspeito principal de crash antes de qualquer UI/log. Removidos do arranque no manifesto; ML Kit inicializa preguiçosamente em fundo com `runCatching`. ProcessLifecycle mantido.
4. **ImageDecoder (API 28) sem guarda** em 4 sítios — novo `compat/LegacyImageDecode.kt` com BitmapFactory no Android 8.
5. **MediaStore API 29** (RELATIVE_PATH/IS_PENDING/cleanPending) — guardas SDK≥29; cleanPending no-op no Legacy. Nota: `MediaStore.Downloads` (classe API 29) continua referenciado nos caminhos de guardar em Download — guardar ficheiros pode falhar no Android 8, mas não crasha o arranque.
6. **`longVersionCode` (API 28)** no ApkUpdater — helper com guarda.
7. **Colisão `followups-v1.json`** entre motor novo e fila antiga — motor novo passa a `followup-checks-v1.json`.
8. **Receivers/descoberta/OCR** só apanhavam `Exception` — passam a `Throwable` (NoClassDefFoundError/UnsatisfiedLinkError já não matam o processo); mDNS legacy e BLE em `runCatching`.
9. **Passos síncronos do `MikaApp.onCreate`** (cápsula, canais, proactivo, shell, recovery, runtime) em `runCatching` com log — uma falha já não derruba o arranque.

## O que continua incerto sem logcat

Sem o log do crash isto é correcção por análise, não garantia. Não foi encontrada chamada API 27+ sem guarda no caminho síncrono próprio; se fechar de imediato outra vez, os suspeitos restantes são: provider de biblioteca restante (Shizuku/androidx.startup), memória/verificação de 35 dex em EMUI fraco (OOM/VerifyError), ou WebView antiga.

## Como capturar o erro no telemóvel (passos simples)

1. Instalar a nova versão, abrir uma vez (crasha), não desinstalar.
2. Ligar o Honor a um PC por USB, activar Depuração USB nas Opções de programador.
3. No PC: `adb logcat -b crash -d > crash.txt` e também `adb logcat -d | grep -i -A 30 "AndroidRuntime\|FATAL"`.
4. Ou sem PC: app «Logcat Reader»/«MatLog» da Play Store, abrir o Mika, voltar ao leitor e exportar as linhas com `FATAL EXCEPTION`.
5. Assinaturas decisivas: `missing prompts/tools/followup.md`, `cannot locate symbol "android_get_device_api_level"`, stack em `MlKitInitProvider`/`InitializationProvider`, `NoClassDefFoundError: android/graphics/ImageDecoder`, `VerifyError`/`OutOfMemoryError`.
6. Também recolher `files/crash/` do app se acessível (CrashGuard grava lá).

## Próxima compilação

Patch `DJANGO-MIKA-2-CRASHFIX.patch` (só código). No Manus: clone + patch + recompilar nativos sandbox (API 26) + `assembleDebug` + verificar prompts dentro do APK + entregar APK primeiro.
