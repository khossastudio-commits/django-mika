# Compilar Mika Legacy (Android 8) no Manus

Pedido pronto a colar no Manus (conta khossastudio@gmail.com, via Google),
com o anexo `CODEX-LEGACY.patch`:

> Compila o APK Android deste projecto open source com as nossas alterações
> (entrada Codex + compatibilidade Android 8). 1) Clona
> https://github.com/wangzan101/Mika (branch principal, v0.1.65).
> 2) Aplica o patch CODEX-LEGACY.patch em anexo (`git apply`).
> 3) Compila com JDK 17 e Android SDK: `./gradlew :app:assembleDebug`.
> O minSdk passou a 26 (Android 8) com core library desugaring; se o lint
> NewApi ou a compilação apontarem chamadas API 29+ sem guarda, corrige com
> guardas `Build.VERSION.SDK_INT` mantendo o comportamento moderno intacto e
> regista cada correcção. 4) Corre os testes novos se possível:
> `./gradlew :core:test --tests "com.wangzan101.mika.core.model.oauth.CodexAuthTest"`.
> 5) Entrega o APK debug para download e um resumo: tamanho, versão,
> minSdk confirmado no APK (aapt2 dump badging), correcções feitas,
> resultado dos testes. Não publiques o código nem faças push.

Notas:
- O patch já inclui a entrada Codex anterior + Legacy (minSdk 26,
  desugaring 2.1.4, LegacyCompat, guarda RoleManager, WRITE_EXTERNAL_STORAGE
  clássico). Não aplicar também o CODEX-LOGIN.patch antigo.
- Localmente não compilou: sandbox sem Java (`JAVA_HOME is not set`).
- Teste no Honor 9 (Android 8): instalar, arrancar, chat, entrada Codex
  (código de dispositivo já activado na conta denzelkhossa2@gmail.com),
  escolher GPT-6 Luna, acessibilidade no ecrã principal. Ecrã virtual,
  depuração sem fio e chamadas autónomas ficam indisponíveis no Legacy.
