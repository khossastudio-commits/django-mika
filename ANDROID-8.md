# Mika para Android 8 — o que dá para fazer (análise do código, 2026-12-16)

Pergunta do Sr. Denzel: «O que dá para fazer se fizermos [o Mika] para Android 8?»
Análise só de leitura sobre o clone em `~/workspace/projects/mika/` (v0.1.65 +
entrada Codex nossa). Nada foi alterado nem compilado.

## 1. SDKs actuais

`app/build.gradle.kts`: **minSdk 29 (Android 10)**, targetSdk 35, compileSdk 36.
É o minSdk 29 que faz o Android 8 (API 26/27) recusar a instalação.
O módulo `core` é Kotlin/JVM puro (sem Android), por isso o cérebro
(modelos, Codex, ferramentas, memória) não depende da versão.

## 2. O que o código usa que não existe no Android 8

O código já tem muitas guardas de versão (83 ficheiros com `SDK_INT`;
guardas para API 30/31/33/34/35/36) — ou seja, muita coisa nova já está
isolada atrás de verificações. O que depende de Android novo:

- **Depuração sem fio com emparelhamento** (API 30+): é a porta de entrada
  do ajudante privilegiado (shell). No Android 8 não existe; restaria ADB
  clássico por rede (porta 5555, precisa de PC/root para ligar) ou root (su),
  que o código também suporta como alternativa.
- **Ecrã virtual de fundo a sério**: criar display virtual existe desde
  API 19, mas lançar e controlar apps noutro display, janelas de
  acessibilidade em todos os displays (`windowsOnAllDisplays`, API 30) e
  gestos dirigidos a outro display (`setDisplayId`, API 30) são Android 11+.
  Sem ajudante shell nem essas APIs, o «operar apps sem ocupar o ecrã» morre.
- **Captura de ecrã por acessibilidade** (`takeScreenshot`, API 30): já está
  guardada — abaixo de 30 devolve falha. Sem ela, o modelo perde a «visão»
  do ecrã principal (resta a árvore de acessibilidade, que é API antiga).
- **Chamadas**: `MikaInCallService` (InCallService é API 23) podia existir,
  mas o código exige API 31 para o acesso telecom completo
  (`CallTelecomAccess`: `SDK_INT >= 31`) e permissões como
  `MANAGE_ONGOING_CALLS`/`CALL_COMPANION_APP` são Android 12+. Atender e
  falar por si no Android 8: não, sem reescrever essa parte.
- **Papel de assistente** (`RoleManager`, API 29): não existe no 8; há
  alternativa antiga (VoiceInteractionService, API 21), mas é outra
  implementação.
- **Permissões e tipos novos no manifest**: `MANAGE_EXTERNAL_STORAGE`
  (30), `QUERY_ALL_PACKAGES` (30), `POST_NOTIFICATIONS` (33),
  `READ_MEDIA_*` (33), `SCHEDULE_EXACT_ALARM` (31), tipos de foreground
  service `specialUse`/`microphone`/`dataSync` (34). No Android 8 são
  simplesmente ignorados — não partem a instalação, mas o código que os
  pede/usa tem de ter caminho alternativo (armazenamento clássico no 8 é
  até mais livre).
- **Voz**: reconhecimento no aparelho (`createOnDeviceSpeechRecognizer`,
  API 31) já está guardado; no 8 fica o reconhecimento do sistema (online)
  ou o offline sherpa-onnx (arm64, não depende da versão do Android).
- **Sandbox Linux / mini apps / web / ficheiros**: executáveis nativos e
  WebView funcionam no 8 (arm64 continua a ser requisito do sandbox e da
  voz offline). Captura de áudio do sistema (API 29) morre.
- **Saúde** (Health Connect, API 28+/app separada): no 8, não.
- Bibliotecas: Compose BOM 2024.12, ML Kit 16, activity-compose 1.9 —
  suportam API 21+, não são o bloqueio. `java.time` é API 26, serve.
  Java 17 no código exige desugaring ou revisão ao baixar o minSdk
  (hoje não há `coreLibraryDesugaring` declarado).

## 3. Cenários

### a) Baixar só o minSdk para 26 e compilar
Compila provavelmente com erros de lint NewApi (chamadas API 29+ sem guarda,
ex.: `RoleManager`, atalhos dinâmicos assumindo minSdk 29) e, mesmo
compilando, **crasha ou falha em execução** nos caminhos que assumem
Android 10+: setup do ajudante (sem depuração sem fio para emparelhar),
ecrã virtual, chamadas, papel de assistente. Esforço pequeno para gerar o
APK, resultado não utilizável sem o trabalho do cenário (b). Não recomendado
como entrega.

### b) Versão reduzida para Android 8 (minSdk 26, funções cortadas com guardas)
Sobrevive, com base nas APIs reais:
- **Chat completo com modelos, incluindo a nossa entrada Codex** (core é
  JVM puro; rede OkHttp; login por código de dispositivo é HTTPS).
- Voz: TTS do sistema, reconhecimento online ou offline sherpa (arm64).
- Web em segundo plano, ficheiros, imagens/vídeos por chave do utilizador.
- Dados directos antigos: SMS, contactos, calendário, registo de chamadas,
  notificações (listener é API 18), localização, tempo de ecrã.
- Automações agendadas/condicionais (alarmes exactos no 8 são livres),
  mini apps, memória, skills, canais remotos (Telegram etc.), MCP.
- **Acessibilidade no ecrã principal**: ler a árvore, tocar/escrever com
  `dispatchGesture` (API 24) — operar apps ocupando o ecrã do utilizador,
  sem captura de imagem do ecrã (só árvore + OCR não se aplica sem imagem).
  É o modo «Django Automate», não o modo Mika.
- Sandbox Linux arm64: sim, se o aparelho for arm64.

Morre ou fica muito reduzido:
- Ecrã virtual de fundo e operar apps sem ocupar o ecrã (a assinatura do Mika).
- Ajudante privilegiado por depuração sem fio (só com root ou ADB clássico
  ligado por PC — impraticável para uso diário).
- Atender/fazer chamadas falando por si (reescrita grande, APIs telecom 12+).
- Papel de assistente por RoleManager, captura de ecrã, áudio do sistema,
  saúde, permissões granulares novas.

Esforço: **médio-grande**. Não é reescrever o app, é: baixar minSdk,
corrigir NewApi sem guarda (dezenas de pontos prováveis), esconder/desligar
setup do ajudante, ecrã virtual, chamadas e assistente atrás de guardas
API 26, caminho de armazenamento clássico, desugaring Java 17, e testar
num Android 8 real (o Honor 9). Riscos: beta que muda depressa (cada
actualização upstream pode partir os cortes), desempenho/RAM em aparelho
antigo (APK ~175 MB, sandbox e sherpa pesados), e segurança de um Android
sem patches com permissões totais.

### c) Não portar; usar o que já existe para Android 8
O **Django Automate já é minSdk 26** (`django-automate-android/app/build.gradle.kts`:
minSdk 26, targetSdk 36) — ou seja, já instala e corre em Android 8 com
chat Codex e acessibilidade no ecrã principal. Para o aparelho Android 8,
ele já entrega a parte que sobreviveria no cenário (b), sem o custo de
manter um fork cortado do Mika.

## Recomendação honesta

Para Android 8, **não vale portar o Mika**: o que o torna Mika (ecrã de
fundo, ajudante por depuração sem fio, chamadas) é exactamente o que o
Android 8 não tem; sobraria um chat com automações — que o Django Automate
já faz nesse aparelho. O Mika fica para um telemóvel Android 12+ (ideal
14+); no Android 8, Automate. Se mesmo assim quiser a versão reduzida do
Mika no 8, é trabalho médio-grande e faço-o com os cortes acima, sabendo
que cada actualização do Mika obriga a reaplicar os cortes.
