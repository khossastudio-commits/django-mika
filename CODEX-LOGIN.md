# Mika — entrada via Codex (alteração local, 2026-12-16)

Alteração feita a pedido do Sr. Denzel sobre o Mika v0.1.65 (código aberto, Apache-2.0,
repositório wangzan101/Mika). Nada foi publicado nem enviado para o GitHub.

## O que mudou

- Nova entrada **«Codex»** em Definições → Modelos → Entrar com conta, ao lado de
  ChatGPT, xAI / Grok e OpenRouter.
- Login por **código de dispositivo**, igual ao `codex login --device-auth`:
  o Mika mostra um código curto, abre `https://auth.openai.com/codex/device`,
  o utilizador introduz o código e confirma com a sua conta ChatGPT.
- **Não bloqueia por plano**: contas **Free, Go, Plus e Pro** fazem o mesmo login.
  Quem decide os modelos e a quota é o servidor da OpenAI, conforme o plano.
- Depois do login, o Mika lista os modelos que a conta pode usar
  (`GET chatgpt.com/backend-api/codex/models`) e o utilizador escolhe o modelo
  principal como nos outros providers. Se a lista vier vazia ou falhar, aparece
  uma lista de reserva com **GPT-6 Luna** em primeiro lugar, depois GPT-5 Codex,
  GPT-5.1 Codex e GPT-5.1 Codex Mini — escolher não garante acesso; a chamada
  é aceite ou recusada pelo servidor conforme o plano.
- As chamadas vão para `https://chatgpt.com/backend-api/codex/responses`
  (Responses API), com o token da conta e o cabeçalho `ChatGPT-Account-Id`.
- O login fica encriptado no telemóvel, como os outros; sair limpa só o telemóvel.
  Nenhuma chave, password ou token está no código.

## Antes de entrar (uma vez)

1. No ChatGPT, abrir **Definições → Segurança** (`chatgpt.com/settings/security`)
   e ativar o **login por código de dispositivo** para o Codex
   («Enable device code sign-in for Codex…»). Sem isto, o código é recusado.
2. No Mika: Definições → Modelos → Entrar com conta → **Codex** → Continuar.
3. Introduzir o código mostrado na página da OpenAI e confirmar com a conta
   ChatGPT (Free, Go, Plus ou Pro). O código vale cerca de 15 minutos.
4. Escolher o modelo principal na lista (Free/Go: **GPT-6 Luna**).

## Limites reais (dezembro de 2026)

- Oficialmente, Free e Go têm Codex com **GPT-6 Luna** (página de preços do
  Codex, «subject to rollout» — pode ainda não estar ativo em todas as contas).
  Modelos acima do Luna são de planos superiores; se escolher um sem acesso,
  o servidor recusa a chamada.
- A OpenAI não publica números de quota para Free/Go; o limite real vê-se no
  painel de uso da conta. Atingido o limite, as chamadas param até renovar.
- Esta entrada reutiliza o cliente público da ferramenta Codex da OpenAI
  (como o Mika já fazia com o xAI). A OpenAI pode restringir este uso;
  nesse caso, a alternativa é chave de API OpenAI ou o login ChatGPT normal.
- O login ChatGPT que o Mika já tinha continua a exigir o scope de plano
  (Plus/Pro); contas Free/Go devem usar esta entrada **Codex**.

## Compilar

Neste sandbox o Gradle não conseguiu arrancar (daemon morre; memória cheia),
por isso **não há APK gerado aqui** e os testes novos não correram.
Para compilar: abrir o projeto no Android Studio (JDK 17, Android SDK),
ou `./gradlew :app:assembleDebug`. Testes do fluxo novo:
`./gradlew :core:test --tests "com.wangzan101.mika.core.model.oauth.CodexAuthTest"`.
