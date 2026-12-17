# Django Mika 2.0 v70 — correções da análise do GPT (2026-12-17)

Código apenas, nada compilado, nenhuma função removida. Árvore local já tinha
crashfix (v68) + diagnóstico (v69, versionCode confirmado 69 antes); agora **70**.
Patch incremental: `DJANGO-MIKA-2-V70.patch` (11.765 bytes, 5 ficheiros,
gerado de snapshot antes/depois e verificado com `git apply` sobre o snapshot).

## O que mudou

1. **Ecrã de erro em processo separado** (achado principal do GPT)
   - `AndroidManifest.xml`: `CrashActivity` com `android:process=":crash"`.
   - `diag/CrashScreen.kt`: novo `ProcessName` (lê `/proc/self/cmdline`, sem API 28+);
     no processo `:crash` o handler só sai, não relança o ecrã (sem loop).
     O processo principal grava `crash-ultimo.txt`, abre a CrashActivity e pode
     morrer sem fechar o ecrã de erro (na v69 morria com ele após 350 ms).
   - `MikaApp.onCreate`: no processo `:crash` retorna logo — nenhuma inicialização
     normal, para o diagnóstico não repetir o crash que veio mostrar.
2. **Arranque progressivo no Legacy (API < 29)** — `MikaApp.kt`, helper `deferHeavy`:
   cápsula, shell manager, phone recovery, canais e proactive arrancam ~2 s depois
   (scope com delay + log), em vez de competir com a primeira interface.
   ML Kit (já em IO) ganha delay de 2,5 s no Legacy. Sandbox mantém o adiamento
   de 6 s da v69. Em API 29+ o comportamento fica exatamente como estava.
   Teach recover, migrações e recuperações de runs ficaram síncronas (dependências
   cedo: `teach` é lateinit usado por eventos de acessibilidade) mas protegidas.
3. **Passos síncronos protegidos** com runCatching + log: log init, crash guard,
   startup chores, feature flags (fallback: construir `FeatureFlags` direto das
   prefs). Os restantes já estavam protegidos na v69.
4. **MainActivity**: `super.onCreate` antes de `enableEdgeToEdge()`;
   `SystemStatusMonitor`/`PhoneServices.of` com retry protegido;
   `ProviderStore.get` protegido — se falhar, mostra mensagem de erro no ecrã
   em vez de fechar em branco (comportamento normal intacto).
5. **versionCode 70** (`app/build.gradle.kts`).

## Providers no manifesto-fonte (verificado, nada removido)

- 6 FileProviders próprios (web, videoplay, attach, report, miniapp, update):
  ativos, `exported=false`, só servem URIs quando usados; construção leve.
- `HelperHandoffProvider`: ativo, exported com permissão INTERACT_ACROSS_USERS_FULL
  (entrada do ajudante shell; necessário).
- `ShizukuProvider`: `enabled=false` por omissão, ligado só em API 31+ (v69).
- `MlKitInitProvider`: removido (`tools:node="remove"`); ML Kit inicializa no código.
- `androidx.startup.InitializationProvider`: ativo com EmojiCompat e
  ProfileInstaller removidos; o que resta de inicializadores vem das dependências
  (ex.: ProcessLifecycle) — confirmar no manifesto mesclado durante a compilação
  (`:app:processDebugMainManifest`), não removido sem certeza.

## Riscos

- Processo `:crash`: a MikaApp nesse processo não inicializa nada; se algum código
  da CrashActivity depender de serviços da app, falha — ela só usa TextView/ficheiro.
  `teach` fica por inicializar nesse processo (ninguém o usa lá).
- Adiamentos Legacy: cápsula/canais/proactive/shell chegam ~2 s mais tarde no
  Android 8; quem os espera cedo deve tolerar (são starts idempotentes com log).
  Se algo depender deles no primeiro segundo, aparece como atraso, não crash.
- Fallback do ProviderStore só muda o caminho de falha (mensagem em vez de crash).
- Não compilado: possíveis erros de compilação só aparecem no Manus
  (ex.: `androidx.compose.material3.Text` usado com nome completo, sem import novo).

## Compilação (quando ele disser)

Preferido: continuar na tarefa Manus existente `jdTD2LXbr0VyJ4TDogxLgO`
(já tem v69 compilada) e aplicar só `DJANGO-MIKA-2-V70.patch`, `assembleDebug`,
confirmar versionCode 70/minSdk 26/arm64 via aapt2, entregar APK primeiro.
Alternativa do zero: clone wangzan101/Mika + `DJANGO-MIKA-2-CRASHFIX.patch` +
`DJANGO-MIKA-2-DIAG.patch` + `DJANGO-MIKA-2-V70.patch` + nativos sandbox API 26.
Plano Free, sem pagamento. Pedir também o manifesto mesclado
(`processDebugMainManifest`) para fechar a questão dos inicializadores.

## Teste no Honor

Instalar por cima (70 > 69), sem desinstalar, abrir uma vez:
- Abre até ao chat/login → causa era arranque pesado/erro de fundo; confirmar
  cápsula/canais a aparecer segundos depois.
- Ecrã de erro fica visível (não desaparece) → captura do texto ou
  `Android/data/com.wangzan101.mika/files/crash-ultimo.txt`.
- Branco e fecha sem ecrã → crash nativo/pré-attachBaseContext; só logcat resolve.
