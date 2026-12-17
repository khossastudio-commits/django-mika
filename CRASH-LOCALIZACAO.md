# Django Mika 2.0 — crash de localização e auditoria API 26 (crashfix2)

Data: 2026-12-17  
Aparelho do crash: HUAWEI STF-L09, Android 8.0.0, API 26  
Versão que crashou: 2.0 (versionCode 72)  
Versão preparada neste patch: 2.0 (versionCode 74), minSdk 26  
Estado: **código corrigido, não compilado, não testado no Honor.**

## 1. Crash reportado

Erro capturado pela tela de crash em 2026-12-17 11:38 CAT:

```text
java.lang.NoSuchMethodError: No virtual method isLocationEnabled()Z in class Landroid/location/LocationManager
at com.wangzan101.mika.cap.phonedata.DeviceData.location(DeviceData.kt:144)
at AndroidPhoneData$read$2 (AndroidPhoneData.kt:74)
thread DefaultDispatcher-worker-5
```

Causa: `LocationManager.isLocationEnabled()` só existe a partir da API 28. No Android 8/API 26 o método não existe; ao ler a localização, o app morria em vez de responder com erro suave.

## 2. Correção direta da localização

- `cap/phonedata/DeviceData.kt`
  - Novo helper privado `isLocationEnabled(lm)`.
  - API 28+: usa `lm.isLocationEnabled`.
  - API 26/27: lê `Settings.Secure.LOCATION_MODE`; se estiver desligado, confirma ainda GPS/network provider com `isProviderEnabled`.
  - Tudo dentro de `runCatching`, com fallback `false`.
  - Usado em `location()` e no estado do toggle `location`.
  - `location()` também trata serviço de localização nulo com `location_unavailable`, sem crash.

- `cap/phonedata/AndroidPhoneData.kt`
  - Leituras/escritas de dados do telemóvel passam a falhar suave: `Throwable` vira resultado `phone_data_error`, exceto cancelamento de coroutine.
  - `SecurityException` continua a propagar quando não dá para repor permissão, para manter o fluxo `permission_missing`.
  - `mediaSource()` também foi protegido com `runCatching`.

- `cap/phonedata/PhoneDataSupport.kt`
  - API 26–28: acesso a media inclui `WRITE_EXTERNAL_STORAGE`, necessário para escrita clássica em armazenamento partilhado.
  - `ACCESS_BACKGROUND_LOCATION` só entra no conjunto de permissões na API 29+; antes fazia a localização parecer sempre sem permissão na API 26.

- `cap/phonedata/DeviceData.kt` — media
  - A coluna `RELATIVE_PATH` (API 29) só é pedida na API 29+.
  - Na API 26–28 a pasta é derivada do caminho `DATA`; antes a query podia falhar com “no such column”.

## 3. Método da auditoria

Foi feita auditoria ao código inteiro, não só ao arranque:

- Três auditorias paralelas por áreas: phone-data/phone/device/assistant/capsule/pocket; media/audio/image/sandbox/browser/miniapp/chat/settings/about; smart-home/interop/remote/connectors/follow-up/voice e restantes áreas.
- Grep sistemático por APIs Android 27+ conhecidas e por nomes distintivos retirados de `api-versions.xml` do Android SDK local.
- Verificação manual de contexto/guarda dos hits relevantes.
- **Lint NewApi não foi executado.** O `app/lint-baseline.xml` existente está desatualizado para este fim: foi gerado quando o minSdk era 29 e não prova segurança na API 26.
- **Não foi compilado**, por instrução expressa. A sintaxe foi revista por leitura de diffs e `git diff --check`, mas isso não substitui compilação.

## 4. Outros crashes prováveis encontrados e corrigidos

Estes eram caminhos que o utilizador podia tocar e que podiam dar `NoSuchMethodError`, `NoSuchFieldError`, `NoClassDefFoundError` ou falha destrutiva na API 26.

### Voz, chamadas e notificações

- `voice/PcmRecorder.kt`: `activeRecordingConfiguration?.isClientSilenced` é API 29+; agora só é lido na API 29+. Antes podia crashar qualquer gravação de voz no Android 8.
- `calls/briefing/AndroidVoiceBriefingAudio.kt`: mesma chamada API 29 protegida.
- `capsule/CapsuleTileService.kt`: `tile.subtitle` / `Tile.setSubtitle` é API 29+; protegido. Antes podia crashar ao abrir o painel Quick Settings depois de ativar o tile.
- `cap/phone/setup/PairingNotifier.kt`:
  - `NotificationChannel.hasUserSetImportance()` é API 29+; protegido.
  - `Notification.Action.Builder.setSemanticAction` é API 28+; protegido.
- `calls/OwnerAskNotifier.kt`: `setSemanticAction` API 28+ protegido.
- `calls/CallRuntime.kt`:
  - `Call.Details.callDirection` é API 29+; protegido.
  - Na API 26–28 a direção é inferida do estado da chamada: ringing = entrada; dialing/connecting/select phone account = saída.
  - Número restrito continua escondido sem tocar em `callDirection` nas APIs antigas.
- `calls/CallStateOps.kt`: `TelephonyManager.isEmergencyNumber` é API 29+; fallback para `PhoneNumberUtils.isEmergencyNumber` na API 26–28.

### Sandbox, ficheiros e shell

- `cap/sandbox/AndroidFdSys.kt` e `cap/phone/shell/ShellFiles.kt`:
  - `OsConstants.O_CLOEXEC` é API 27+ e não é constante compile-time.
  - Agora usa-se `LegacyCompat.oCloexecFlag`: valor real na API 27+, literal Linux `524288` (`0o2000000`) na API 26.
  - Isto era especialmente grave no sandbox: podia falhar em operações de ficheiros do workspace.
- `cap/sandbox/GrantedFolderFiles.kt`: `DocumentsContract.QUERY_ARG_DISPLAY_NAME` é API 29+; só é enviado na API 29+.
- `cap/phone/shell/ShellClipboard.kt`: `ClipboardManager.clearPrimaryClip()` é API 28+; fallback com clip vazio na API 26/27.
- `cap/phone/shell/ShellClipOps.kt`: `unsafeCheckOpNoThrow` é API 29+; fallback para `checkOpNoThrow` antigo.
- `cap/phone/shell/ShellSystemAudio.kt`: captura de playback API 29+ explicitamente saltada na API 26–28, com fallback `REMOTE_SUBMIX`, em vez de depender de apanhar `NoClassDefFoundError`.

### Assinaturas, updates e helper

- `about/ApkUpdater.kt`:
  - `PackageInfo.signingInfo`/`SigningInfo` são API 28+; protegidos.
  - Na API 26/27 usa-se o campo clássico `signatures`.
  - Histórico de assinaturas devolve conjunto vazio antes da API 28.
  - Antes podia crashar na verificação de update.
- `compat/LegacyCompat.kt`: novos helpers `signingFlags()` e `signerCertBytes(info)`.
- `cap/phone/setup/UsbStartScript.kt` e `cap/phone/shell/HelperProcess.kt` passam a usar esses helpers; antes podiam falhar em silêncio na API 26: script USB não escrito e helper a rejeitar-se a si próprio.

### MediaStore, exportações e downloads

Problema geral: várias APIs de MediaStore são API 29+: `RELATIVE_PATH`, `IS_PENDING`, `MediaStore.Downloads.EXTERNAL_CONTENT_URI`, `OWNER_PACKAGE_NAME` em queries de limpeza e afins. Em alguns sítios o update final `IS_PENDING = 0` sem guarda podia falhar e levar à remoção do ficheiro acabado de guardar.

Correções:

- Update `IS_PENDING = 0` protegido com API 29+ em:
  - `about/QrImage.kt`
  - `cap/audio/AudioExporter.kt`
  - `cap/image/ImageExporter.kt`
  - `cap/phonedata/SystemAudioData.kt`
  - `cap/sandbox/ShareExporter.kt`
  - `media/AudioShareExporter.kt`
  - `media/ShareFileExporter.kt`
  - `media/VideoExporter.kt`
- `MediaStore.Downloads.EXTERNAL_CONTENT_URI` removido dos caminhos de guardar em API antiga através de `LegacyCompat.downloadsCollection()`:
  - API 29+: coleção Downloads.
  - API 26–28: coleção clássica `MediaStore.Files.getContentUri("external")`.
- Caminho clássico `DATA` adicionado na API 26–28 via `LegacyCompat.legacyDownloadData(...)` para downloads/exportações, e caminhos clássicos equivalentes para imagens/áudio/vídeo/QR/system audio:
  - `Pictures/Mika`
  - `Music/Mika`
  - `Movies/Mika`
  - `Download/Mika` e subpastas de partilha
- Limpezas `cleanPending()` que consultam colunas API 29 foram saltadas na API 26–28.
- `browser/BrowserDownloads.kt`:
  - Construção do pedido DownloadManager protegida com `runCatching`.
  - Na API 26–28 o destino passa a ser a pasta externa da app (`setDestinationInExternalFilesDir`), sem exigir `WRITE_EXTERNAL_STORAGE` para download público.
- `browser/AuthenticatedBrowserDownloads.kt`:
  - Coleção deixa de ser inválida/nula na API antiga: usa Files + `DATA` em `Download/Mika Browser/...`.
  - `RELATIVE_PATH`/`IS_PENDING` só na API 29+.
  - Publicação protegida; limpeza de interrompidos e listagem de concluídos por colunas API 29 saltadas na API 26–28, mantendo transferências ativas.
  - Antes downloads com cookie/blob/data podiam falhar em silêncio no Android 8.

### Chat/anexos e overlay

- `chat/ui/AttachSources.kt`:
  - `ContentResolver.loadThumbnail` é API 29+; fallback `LegacyImageDecode.fromUri` com BitmapFactory.
  - Query de fotos recentes usa URI clássico `EXTERNAL_CONTENT_URI` antes da API 29.
- `cap/phone/a11y/OverlayHost.kt`:
  - `ViewTreeObserver.registerFrameCommitCallback` é API 29+; fallback `postOnAnimation` na API 26–28.
  - Isto foi encontrado na verificação cruzada com `api-versions.xml`; sem guarda podia crashar no caminho de overlay/acessibilidade.

### Assistant

- `assistant/AssistantSession.kt` e `assistant/AssistScreen.kt`:
  - Adicionado callback clássico `onHandleAssist(Bundle, AssistStructure, AssistContent)`, que é o chamado na API 26–28.
  - O callback com `AssistState` é API 29+; sem o clássico, no Android 8 a estrutura do ecrã nunca chegava e o painel caía no timeout.
  - `AssistScreen.build` foi refatorado para núcleo comum, com `buildLegacy(...)` para API antiga.

## 5. Degradações funcionais corrigidas

Nem tudo crashava; algumas coisas falhavam em silêncio ou diziam sempre “sem acesso”.

- `compat/LegacyCompat.kt`: novo `notificationListenerGranted(context, component)`.
  - API 27+: `NotificationManager.isNotificationListenerAccessGranted`.
  - API 26: lê `Settings.Secure` `enabled_notification_listeners`.
- `proactive/ProactiveRuntime.kt` e `miniapp/ui/MiniAppFeedsSheet.kt` passam a usar esse helper. Antes, na API 26, proactive/feeds de notificações podiam parecer sempre sem acesso e entrar em ciclo de pedido de permissão.
- `settings/SystemPermissions.kt`, `calls/CallStandbyRecoveryJob.kt`, `calls/ui/CallDeviceReadiness.kt`, `task/ui/ScreenOffSetup.kt`:
  - `ActivityManager.isBackgroundRestricted` é API 28+.
  - Centralizado em `LegacyCompat.isBackgroundRestricted(context)`, devolvendo `false` antes da API 28 em vez de mascarar leituras de bateria através de exceção apanhada.
- `settings/SystemStatusMonitor.kt`: verificado — `unsafeCheckOpNoThrow` só é alcançado na API 33+ nesse caminho; sem alteração necessária além da revisão.

## 6. Verificado como seguro ou já protegido

Exemplos revistos e considerados seguros/protegidos para API 26, dentro do alcance desta auditoria:

- BLE/mDNS smart-home e permissões legacy de localização para BLE.
- Follow-ups/alarmes exatos com guardas existentes.
- Health Connect gated para API 34.
- RoleManager API 29 protegido.
- `takeScreenshot`, `WindowInsets.Type`, `currentWindowMetrics` API 30 protegidos ou com fallback.
- `layoutInDisplayCutoutMode` API 28 protegido nos sítios revistos, incluindo Pocket/Overlay.
- ImageDecoder API 28 com `LegacyImageDecode`.
- `SmsManager.createForSubscriptionId` API 31 protegido.
- PackageInfoFlags API 33 protegido.
- `registerReceiver` com `RECEIVER_NOT_EXPORTED` API 33 protegido.
- `startForeground` tipado API 29 protegido.
- `SSLSockets.exportKeyingMaterial` falha de forma esperada antes da API 31 no caminho ADB; não é crash novo do app principal.
- LocaleManager API 33, ApplicationExitInfo API 30, RecognitionSupport API 33, RuntimeShader/RenderEffect API 33/31 protegidos.
- `AudioFocusRequest`, `NotificationChannel` e `Notification.Builder(channel)` são API 26 exatos.
- `java.time` está desugared (`coreLibraryDesugaring`).
- Módulo `core` é JVM-puro, sem imports Android.
- Atributos/permissões do manifest posteriores à API 26 são ignorados pelo Android 8; não impedem instalar/abrir.
- Constantes compile-time inlined são inofensivas por si só, por exemplo `FLAG_MUTABLE`, `GLOBAL_ACTION_LOCK_SCREEN`, `TYPE_MAGNIFICATION_OVERLAY` e strings de permissões health. Nota: `GLOBAL_ACTION_LOCK_SCREEN` em API antiga tende a devolver `false`; bloquear após tarefa fica degradado, sem fallback implementado nesta ronda.

## 7. O que continua incerto / riscos honestos

1. **Não compilado.** Pode haver erro de compilação Kotlin/Android que só aparece no Manus/Android Studio. Não afirmar que compila.
2. **Não testado no Honor.** Só o teste no aparelho confirma localização, voz, sandbox, tile QS, pairing, exportações e downloads.
3. **Lint NewApi não executado.** A auditoria foi grep + revisão manual + `api-versions.xml`; é forte, mas não é prova formal de ausência total de APIs novas sem guarda.
4. **Shell/virtual display na API 26 continua incerto.** Há um cluster de reflexão (`ActivityTaskManager`, `TaskInfo`, `WindowContainerTransaction`, `InputEvent.setDisplayId`, etc.) com fallbacks, mas lançar apps em display virtual provavelmente continua a falhar no Android 8. Não foi reescrito nesta ronda por ser grande e arriscado.
5. **Helper shell via USB/root/Shizuku na API 26 continua incerto.** O shell builtin está gated para API 31+; caminhos externos podem variar por aparelho/ROM.
6. **`WRITE_EXTERNAL_STORAGE` em runtime:** o manifest declara a permissão com limite antigo, mas nem todos os fluxos UI a pedem explicitamente. Mitigações aplicadas: conjunto Access.Media inclui WRITE na API 26–28, downloads do browser usam pasta da app, exportações usam DATA clássico. Ainda assim, exportações para armazenamento partilhado podem dar `SecurityException` se o utilizador nunca conceder armazenamento. No Android 8, conceder READ normalmente concede também WRITE por serem do mesmo grupo, mas deve ser confirmado no Honor.
7. **Classes API nova referenciadas em tipos/campos:** há casos em que uma classe carregada na API 26 referencia tipos novos em campos/assinaturas, por exemplo listener de dispositivo de comunicação API 31 em voice-call. A ART costuma resolver preguiçosamente e só falhar se o caminho for executado; os caminhos executáveis foram protegidos, mas isto só se confirma em aparelho.
8. **Assistant/AssistState na API 26:** foi adicionado o callback clássico, mas a interação completa do assistente no Honor precisa de teste real.
9. **Patch cumulativo:** `DJANGO-MIKA-2-CRASHFIX2.patch` é gerado contra o HEAD atual do repositório (`63f9853`) e inclui o trabalho Django Mika acumulado na árvore, não apenas o diff mínimo deste crash. Foram excluídos ficheiros `*.patch` e `*.apk` do patch gerado.

## 8. Teste recomendado depois de compilar

Instalar por cima da versão atual no Honor e testar, por esta ordem:

1. Abrir o app e confirmar que continua a abrir.
2. Pedir localização / phone-data location com localização ligada e desligada.
3. Gravar nota de voz / usar entrada de voz.
4. Usar sandbox: criar, ler, editar e guardar ficheiro; exportar/partilhar ficheiro.
5. Ativar tile Quick Settings da cápsula e abrir o painel QS.
6. Abrir estado/pairing do telemóvel e ecrãs de permissões/bateria.
7. Anexar foto recente no chat.
8. Exportar imagem, áudio, vídeo, QR e ficheiro para Downloads/galeria.
9. Fazer download no browser interno, incluindo download com cookie/blob se possível.
10. Testar assistente/cápsula/overlay sem crash.
11. Se crashar, guardar `Android/data/com.wangzan101.mika/files/crash-ultimo.txt` ou screenshot da tela de crash.

## 9. Conclusão honesta

O crash de localização foi corrigido na origem e a leitura de dados do telemóvel passou a falhar suave. A auditoria encontrou vários outros pontos reais de crash/degradação na API 26 — voz, tile QS, pairing, sandbox `O_CLOEXEC`, assinaturas de update, MediaStore/downloads, anexos, overlay e assistant — e todos os encontrados foram corrigidos com guarda + fallback, sem remover funcionalidades.

Não é honesto dizer “está resolvido no telemóvel” ainda: falta compilar e testar no Honor.
