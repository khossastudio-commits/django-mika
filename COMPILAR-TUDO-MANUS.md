# Compilar Mika completo (Legacy + follow-ups + SSH + casa + ecrã) no Manus

Preparado a 16 Dez 2026 à noite, à espera da ordem do Sr. Denzel
(«Compila tudo agora no Manus» / «Continua só código» / «Pausa o Mika»).
Nada foi enviado nem compilado ainda.

## Anexo

- `CODEX-LEGACY-FOLLOWUP-SMARTHOME-AGENT-SSH-SETTINGS.patch`
  (1.019.532 bytes, 144 ficheiros,
  sha256 `8bcd4b5fa6bb851a805be22a5465864a8c16422f45b70351a23a436f9ada8d8c`)
- Este patch é cumulativo: Codex + Legacy Android 8 + follow-ups +
  interoperabilidade/casa inteligente + follow-ups no agente + SSH +
  ecrã de definições. Não aplicar nenhum patch anterior por cima.

## ⚠️ Lição da compilação anterior (não repetir)

Na compilação Legacy de 16 Dez, o Manus corrigiu 108 achados NewApi em
39 ficheiros, mas essas correcções ficaram só dentro da tarefa do Manus —
não voltaram para o nosso patch. Numa compilação nova a partir do clone
limpo, esse trabalho tem de ser refeito. Por isso, desta vez o pedido
exige a devolução do **patch completo final** (todas as alterações,
incluindo as correcções do Manus), para nunca mais se perder código
entre compilações.

## Pedido pronto a colar no Manus

Conta khossastudio@gmail.com (via Google), plano Free, sem pagamento.
Anexar o patch acima.

> Compila o APK Android deste projecto open source com todas as nossas
> alterações (entrada Codex, compatibilidade Android 8, follow-ups,
> dispositivos remotos SSH, casa inteligente e ecrã de definições).
>
> 1. Clona https://github.com/wangzan101/Mika (branch principal,
>    v0.1.65) e aplica o patch em anexo com `git apply`.
> 2. Compila com JDK 17 e Android SDK 36: `./gradlew :app:assembleDebug`.
>    O minSdk é 26 (Android 8) com core library desugaring. Se o lint
>    NewApi ou a compilação apontarem chamadas API 29+ sem guarda,
>    corrige com guardas `Build.VERSION.SDK_INT` e alternativas clássicas,
>    mantendo o comportamento moderno intacto — na compilação anterior
>    foram 108 achados em 39 ficheiros, espera algo parecido. Regista
>    cada correcção. Erros de tipos Compose no ecrã de definições também
>    são esperados: corrige sem mudar o desenho nem os textos.
> 3. Regenera os goldens de prompt e revê o diff:
>    `./gradlew :core:test -PupdateSnapshots`. Se o `ToolRiskTest`
>    falhar por faltarem `followup`/`remote_device` nos conjuntos,
>    junta-os. Corre depois `:core:test` completo e
>    `./gradlew :app:testDebugUnitTest --tests "*followup*" --tests "*remote*" --tests "*SettingsNavigation*"`.
>    Erros MissingTranslation no lint (strings novas sem tradução em
>    línguas secundárias) são conhecidos e aceites — não bloqueiam.
> 4. Entrega três coisas: (a) o APK debug para download; (b) um
>    **patch completo final** com TODAS as alterações em relação ao
>    clone limpo, incluindo as tuas correcções (`git add -A && git diff --cached > mika-completo.patch`),
>    para guardarmos o código exacto que compilou; (c) um resumo:
>    tamanho do APK, minSdk confirmado no APK (`aapt2 dump badging`),
>    correcções feitas, resultado de cada conjunto de testes.
> 5. Não publiques o código, não faças push, não gastes créditos pagos.

## Depois da compilação (django)

1. Guardar o patch completo devolvido como nova base (substituir a
   cadeia de patches), registar sha256.
2. APK no Drive com link público confirmado, link aqui no chat.
3. Guião de teste no Honor, por esta ordem (detalhe nos relatórios):
   arrancar → chat Codex (khossastudio já activado) → Definições →
   Computadores e casa → registar PC (IP Tailscale), copiar chave
   pública, fingerprint, leitura `hostname`, escrita com confirmação →
   follow-up criado pela conversa → descoberta de casa na rede local.
   Primeiro teste seguro: nada de enviar/publicar/apagar sem confirmação.
