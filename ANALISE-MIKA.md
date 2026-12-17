# Análise completa do Mika — a partir do código (16 Dez 2026)

Pedido do Sr. Denzel: «Baixa o código e veja tudo que ele pode fazer» + «Como ele
funciona?».

- Repositório: https://github.com/wangzan101/Mika, clonado para
  `~/workspace/projects/mika/` (depth 1, 5.642 ficheiros, 343 MB).
- Commit analisado: `63f9853b4378e69a764088d16f0f0ae0c708ac7e`,
  2026-12-15 15:55 -0800, «release: bump version to 0.1.65 (versionCode 66)».
- Licença: **Apache-2.0** (LICENSE + NOTICE). Componentes de terceiros com as
  suas licenças; o sandbox usa PRoot (GPL-2.0-or-later) como processo filho.
- Estado: **beta público inicial** (o próprio projecto diz: testado sobretudo
  num telemóvel Android 14; funcionalidades e interface mudam depressa, pode
  haver mudanças incompatíveis entre versões).
- Nada foi instalado nem executado; só leitura do código e da documentação.

## O que é, em uma frase

Um assistente de IA que vive dentro de um telemóvel Android: diz-se uma frase
(no chat, por voz, por chamada ou de outro app/computador) e ele faz o trabalho
em segundo plano — opera apps, navega na web, corre código, cria imagens e
vídeos, atende e faz chamadas, lê e escreve os dados do telemóvel — sem ocupar
o ecrã principal e sem servidor próprio. O cérebro é um modelo de IA que o
utilizador liga (chave API ou conta); o Mika em si é gratuito.

## Tudo o que ele pode fazer, por áreas

### 1. Conversar (chat e voz)
- Chat dentro do app, com várias conversas; pode-se falar com ele enquanto ele
  trabalha (acrescentar, corrigir, perguntar como vai, mandar parar; depois
  «continua» retoma onde ficou).
- Uma mensagem pode lançar várias coisas; tarefas que operam apps correm em
  paralelo (normalmente 2; 1 abaixo de Android 14 ou em telemóveis fracos),
  as restantes esperam em fila.
- Voz: segurar para falar (reconhecimento do telemóvel, grátis; ou modelo de
  voz de um fornecedor; ou pacote de voz offline descarregável — SenseVoice
  ~240 MB, Dolphin ~104 MB, Whisper Base ~161 MB, Whisper Small ~375 MB, só
  arm64, voz não sai do telemóvel).
- Lê as respostas em voz alta (TTS do sistema ou de um fornecedor), se ligado.
- Chamada de voz dentro do app (conversar com ele como uma chamada).
- Cápsula flutuante sobre qualquer app: ver progresso/resultado, «perguntar
  sobre este ecrã» (manda captura do que se está a ver, pode recortar e
  anotar), falar, escrever, tarefas guardadas.
- Como assistente digital padrão: pressionar o botão de ligar chama-o com o
  ecrã actual anexado.
- Exportar conversas (Markdown, JSON, HTML, PDF), com segredos sempre
  escondidos e opção de esconder números/emails/caminhos.

### 2. Operar qualquer app (o coração do Mika)
- Abre apps num **ecrã virtual de fundo** separado e lê, toca, escreve e faz
  scroll lá, enquanto o utilizador continua a usar o telemóvel normalmente.
  Uma miniatura ao vivo no chat mostra o que ele está a fazer.
- Funciona com qualquer app instalado, sem integração por app: lê a estrutura
  da interface (acessibilidade), usa OCR embutido quando a interface não se lê,
  e com modelo de visão encontra botões/campos em capturas de ecrã.
- Lê listas longas e históricos de conversa ecrã a ecrã (ex.: resumir o grupo
  de hoje).
- Reconhece diálogos do sistema («abrir com qual app», app duplicado, salto
  para página de pagamento) e continua ou pára para o utilizador decidir.
- Login, códigos de verificação e pagamentos: chama o utilizador, o app passa
  para o ecrã principal, ele faz a sua parte e devolve; o Mika verifica e
  continua.
- «Faz isto nesta página»: move o app aberto no ecrã principal para o fundo e
  continua daí; no fim pergunta se deve pôr o app de volta.
- Salta anúncios de abertura (splash ads) automaticamente (ligado por omissão).
- No fim, os apps ficam em segundo plano na página onde terminaram (nunca
  saltam para a frente); app a tocar som/vídeo é fechado, salvo ordem contrária.
- Conhecimento de uso embutido (ficheiros de texto) para ~47 apps e ~29 sites
  (WhatsApp, Instagram, TikTok, Telegram, Discord, Slack, Gmail, Google
  Calendar/Maps, Amazon, Uber, Spotify, YouTube, X, LinkedIn, Netflix, GitHub,
  Chrome, ChatGPT e muitos apps chineses). O que não está na lista funciona na
  mesma, só com mais voltas. O conhecimento está escrito em chinês; o modelo
  lê-o sem problema.
- Ritmo moderado entre acções e esperas em sites que limitam velocidade;
  reconhece páginas anti-bot e entrega ao utilizador em vez de forçar.

### 3. Chamadas telefónicas com IA
- **Atende chamadas** por si (manual ou automático): saudação configurável,
  instruções para a IA (com prazo de validade), persona/voz, quem atender
  (desconhecidos por omissão; só lista; todas; certos tipos), quem nunca
  atender (atende sempre o dono).
- **Faz chamadas** com um objectivo dito em uma frase, no SIM escolhido
  (dual-SIM), e conversa pelo utilizador. Modelos de chamada guardados
  (restaurante, salão, hotel…) encriptados no telemóvel.
- Se o outro lado perguntar algo que só o dono sabe, manda notificação; a
  resposta escrita na notificação é passada à chamada.
- Cada chamada IA dura no máximo 10 minutos (limite do Mika).
- Depois: transcrição no histórico, resumo, tarefas e rascunho de mensagem de
  seguimento (revisto pelo utilizador; não envia sozinho).
- Dois modos: **Standard** (ouvir → transcrever → modelo de chat pensa →
  falar; cada resposta demora uns segundos) e **Realtime** (modelo de voz em
  tempo real, ex.: OpenAI Realtime ou Doubao; mais rápido e interrompível,
  áudio vai para o serviço e pode custar).
- Perguntado a sério se é um robô, diz a verdade: é uma IA.
- Depende do áudio de chamada do telemóvel: em alguns modelos o outro lado não
  ouve a IA; gravação automática/assistentes do fabricante podem roubar o
  áudio (há lista de verificação de configuração).

### 4. Dados do telemóvel, directos (sem abrir apps)
Lê e escreve directamente: SMS (incluindo códigos de verificação), registo de
chamadas, contactos, calendário, dados de saúde (passos, ritmo cardíaco, sono,
distância, calorias, peso, exercício), fotos e ficheiros, notificações, área
de transferência, localização, tempo de ecrã e definições do sistema.
- Liga/desliga Wi-Fi, Bluetooth, dados móveis e Não Incomodar.
- Gere apps: forçar paragem, limpar dados, desactivar, desinstalar (limpar/
  desinstalar pergunta primeiro).
- Envia SMS directamente; apaga SMS/registos/contactos/eventos directamente.
- Grava o áudio que o telemóvel está a tocar.
- Alarmes e temporizadores pelo relógio do sistema.
- Uma vez ligado o ajudante interno, as permissões são concedidas de uma vez,
  sem o utilizador tocar em nada; permissão que não se concede não parte nada
  — ele abre o app correspondente e trabalha lá.
- Leitura de notificações (opcional, desligado por omissão): lê notificações
  dos apps escolhidos, manda ao modelo (leve, se houver) e destaca as que
  valem a pena ver na cápsula; guarda texto encriptado até 2 dias e faz
  resumos diários/semanais/mensais; nunca responde sozinho nem fala sem ser
  chamado; inferências sensíveis (saúde, finanças, religião, política,
  sexualidade…) nunca são guardadas.

### 5. Web (navegador embutido)
- Abre qualquer site em segundo plano e opera a página com cliques e teclado
  reais; modo desktop por omissão.
- Lê o texto da página e os dados que a página recebe; descarrega e carrega
  ficheiros.
- Sessões ficam guardadas: o utilizador pode navegar ele mesmo no navegador do
  Mika e os sites onde entrou ficam disponíveis para o Mika.
- Pesquisa web com fontes citadas nas respostas.
- Com aprovação, põe um link/resultados no navegador visível do utilizador;
  para site com login, abre a página «entrar para o Mika» para o utilizador
  entrar ele mesmo.

### 6. Ficheiros e código (sandbox Linux)
- Cada conversa tem um espaço de trabalho Linux (Alpine) que corre **Python,
  Node e shell** no telemóvel: gráficos a partir de contas, juntar tabelas de
  capturas num Excel, transcrever gravações para notas de reunião, juntar
  fotos de recibos num PDF, traduzir PDFs, etc.
- Partilhar ficheiros para o Mika pela folha de partilha do Android (até 9
  ficheiros, 200 MiB cada); resultados voltam na conversa e podem guardar-se
  em Download/Mika.
- Biblioteca de ficheiros de todas as conversas; terminal próprio para o
  utilizador correr comandos no mesmo espaço (o Mika não vê o terminal).
- Online por omissão (pode desligar-se); **só arm64** — noutros telemóveis o
  app instala na mesma e o sandbox mostra «não suportado neste aparelho».
- Pastas concedidas: pode trabalhar em pastas que o utilizador autoriza.

### 7. Imagens e vídeos
- Criar e editar imagens (ex.: trocar o fundo de uma foto, fazer um cartaz com
  PNG e PDF A4 para imprimir) com OpenAI ou Gemini e outros fornecedores
  (Qwen/Wan, Seedream, Zhipu, SiliconFlow, MiniMax, xAI…), sempre na chave do
  utilizador.
- Criar vídeos curtos a partir de texto/foto (Seedance/Volcengine, Sora/OpenAI,
  Wan, CogVideoX, Hailuo, Kling…), na chave do utilizador; testar um modelo de
  vídeo gera mesmo um clipe curto e o fornecedor cobra.
- Guardar imagens/áudio na galeria (pergunta ou não, conforme definição).

### 8. Automações, tarefas e mini apps
- Tarefas agendadas e condicionais: «lembra-me amanhã às 9», «vê o tempo todas
  as manhãs e diz só se chover», «avisa quando baixar mais de 50» (compara com
  a última vez), vários horários por dia/semana, histórico das últimas 10
  execuções, pausar/copiar/apagar, correr agora.
- Com ecrã desligado/bloqueado: Android 13+ acorda e desbloqueia se «Acordar e
  desbloquear» estiver ligado (por omissão) e o PIN/palavra-passe estiver
  guardado; Android 12 não consegue desbloquear com PIN; padrão de desbloqueio
  nunca é desbloqueado automaticamente.
- Tarefas guardadas (modelos com espaços para preencher, até 12 campos) e
  tarefas em cadeia (vários passos por ordem).
- Trabalhos em lote (ex.: saudar/candidatar um a um): começam logo, esperam um
  intervalo aleatório entre itens e param quando o site diz que atingiu limite.
- **Mini apps**: pede-se «faz-me um registo de despesas» e ele cria uma
  ferramentazinha com dados e ecrã próprios; pode registar e consultar pelo
  chat («almoço 35»), com desfazer; fontes de dados automáticas (agendada,
  condição web, notificação); versões com voltar atrás; atalho no ecrã
  principal ou na cápsula; exportar/importar como ficheiro para partilhar (sem
  dados, por omissão). Acções em script precisam do sandbox (arm64).

### 9. Memória, skills e aprendizagem
- Memória de factos, preferências e modos de fazer ditos explicitamente pelo
  utilizador; visível, editável e apagável item a item; guardada encriptada;
  senhas/códigos/cartões só se o utilizador pedir para guardar.
- Resumo curto de cada trabalho feito, consultado quando se diz «faz como da
  outra vez» (não aparece na página de memória).
- **Skills**: trabalhos concluídos viram skills em experiência — a que resulta
  fica regular, a que falha sempre é desligada; ver/activar/editar/partilhar/
  apagar em Definições › Skills; importar de link GitHub, SKILL.md, zip ou
  texto.
- **Ensinar o Mika**: fazer uma vez no telemóvel e ele aprende como skill.
- Notas próprias sobre como cada app funciona e rotas de toques que resultaram;
  regista, usa e aposenta sozinho (não aparecem nas definições).
- Replay de rotas: repetir o caminho que já resultou, sem gastar modelo nos
  passos conhecidos.
- Persona configurável (como ele fala) e escrita de persona documentada.

### 10. Modelos de IA (o cérebro é do utilizador)
- Não traz modelo: liga-se um fornecedor. O modelo principal tem de suportar
  chamada de ferramentas (tool calling) — o Mika testa antes de aceitar.
- Papéis: modelo principal (faz o trabalho), modelo de visão (lê ecrãs/
  capturas; desligado por omissão ou «usar o principal»), modelo leve (trabalhos
  pequenos: julgar resultados, extrair memórias, perceber intenções), voz
  (ouvir/falar), imagem, vídeo, pesquisa, modelo de decisão opcional (Jev).
- Fornecedores com preset: DeepSeek, Qwen/Alibaba, Kimi, Zhipu, SiliconFlow,
  Volcengine Ark, MiniMax, StepFun, Tencent Hunyuan, Baidu Qianfan, OpenRouter,
  OpenCode Go, Anthropic, Gemini, OpenAI, xAI, Mistral, Groq, Cloudflare
  Workers AI, Ollama, LM Studio e mais; qualquer outro por endpoint
  personalizado (OpenAI-compatível, Anthropic, Gemini ou OpenAI Responses),
  incluindo modelo a correr no computador/rede local do utilizador.
- **Entrar com conta, sem chave**: ChatGPT (Plus/Pro, usa o plano), xAI/Grok
  (SuperGrok ou X Premium+; usa a entrada pública da ferramenta oficial da xAI,
  que pode restringir este uso; alguns planos dão 403), OpenRouter (autorização
  oficial; cria uma chave «Mika» paga do saldo).
- Várias chaves por fornecedor com rotação e arrefecimento em limite (429);
  modelos de reserva em cadeia; grupos de modelos (trocar por ordem, rodar por
  conversa, mais rápido recentemente) — se um membro falha, o pedido (capturas
  incluídas) pode ir para outro fornecedor do grupo.
- Esforço de raciocínio ajustável onde o modelo suporta; janela de contexto e
  compactação configuráveis; proxy de rede próprio (http/socks5) para modelos,
  navegador, actualizações e sandbox.
- Contagem de tokens por dia/fornecedor/modelo; estimativa de custo em yuan só
  para a API oficial DeepSeek; saldo visível para DeepSeek, Kimi, SiliconFlow
  e OpenRouter.
- Voz: serviços com chave (Alibaba, Volcengine/Doubao, MiniMax, SiliconFlow,
  Zhipu, Xiaomi MiMo, Tencent, iFlytek, OpenAI, Gemini, Azure, ElevenLabs,
  Deepgram, Groq), reconhecimento e TTS do telemóvel grátis, pacotes offline.

### 11. Usar de fora do telemóvel
- **Canais de mensagens**: WeChat (QR), Telegram, Discord e Slack (bot próprio
  do utilizador) — manda-se uma frase de qualquer aparelho, ele faz no
  telemóvel e devolve texto e imagens. Por omissão só chat privado da conta
  emparelhada; Telegram/Discord/Slack podem abrir-se a grupos por degraus
  (responder a @, qualquer pessoa conversar, qualquer pessoa mandar no
  telemóvel — este último com confirmação e só para grupos de confiança).
  Feishu por conector no computador.
- **Do computador**: CLI + Skill ou MCP para agentes de IA no computador
  (Claude Code, Codex…) lhe passarem tarefas; USB com token, Wi-Fi/rede
  privada, Tailscale ou gateway próprio (companions/relay em Go). Confirmações
  de pagamento continuam no telemóvel.
- Extensões: servidores MCP (Notion, GitHub…) como cliente, e **plugins**
  (zip com skills; plugins com scripts correm como o Mika, fora do sandbox —
  podem ler conversas, memória e chaves: só instalar de confiança; o app avisa).
- Backup/exportar/importar dados; actualizações só dos Releases do GitHub (ou
  espelhos configuráveis, com verificação de pacote/versão/assinatura).

### 12. Transparência
- Cada tarefa tem registo passo a passo: o que tocou/escreveu e o resultado;
  replay visual dos passos.
- Resumo de cada tarefa: tempo total, idas ao modelo, tokens, tempo até à
  primeira resposta.
- Fontes nas respostas geradas pelo sistema (páginas lidas, capturas), não
  escritas pelo modelo.
- Ao parar, escreve o que fez, o que viu, quantas vezes enviou algo e o que
  falta.

## Como funciona por dentro (linguagem clara)

1. **Dois módulos**: `:core` (Kotlin puro, sem Android: ciclo do agente,
   ferramentas, memória, conhecimento, gatilhos, registos — testável no
   computador com modelo falso) e `:app` (o telemóvel: interface Compose,
   serviço em primeiro plano, ecrã virtual, acessibilidade, navegador WebView,
   sandbox, armazenamento). Mais programas companheiros fora do APK (CLI do
   computador, conector Feishu, gateway relay em Go).
2. **Recepção e despacho**: cada conversa tem uma «recepção» que conversa com o
   utilizador, despacha o trabalho, recebe acrescentos/correções e relata. Cada
   coisa despachada abre uma sub-conversa própria e entra no serviço de
   tarefas, que gere fila, paralelismo e fecho. Origens: interface, canais de
   mensagens, gatilhos agendados/condicionais, computador (CLI/MCP) e
   sub-tarefas — cada origem tem capacidades próprias numa tabela única (ex.:
   grupos e estranhos não mandam no telemóvel; pagamento só se confirma no
   telemóvel).
3. **Ciclo do agente**: o modelo recebe o pedido, o contexto (conversa,
   memória, conhecimento do app/site, skills) e a lista de ferramentas; decide
   a próxima acção chamando uma ferramenta; o resultado volta ao modelo; repete
   até responder sem ferramentas (isso é a resposta) ou declarar que não deu
   (`end_not_done`, com o que fez, onde travou e o que está no ecrã). Há
   guardas anti-bloqueio (acção sem efeito, voltar ao mesmo ecrã, andar em
   círculos, falhas demais), repetições com espera em erros temporários,
   compactação de contexto e verificação de linguagem da resposta. Sem limite
   de passos por omissão nas tarefas principais; sub-agentes têm limite
   (15 por omissão, até 40).
4. **Ecrã virtual de fundo**: um «ajudante do telemóvel» (phone helper) é
   iniciado por **depuração sem fio** (emparelhar uma vez; ou por USB a partir
   de um computador) e corre com identidade shell. É ele que cria o ecrã
   virtual onde os apps abrem, concede permissões de uma vez, liga a
   acessibilidade sozinho (evita o bloqueio «definição restrita» de apps fora
   da loja) e religa a depuração quando ela cai. Sem root e sem computador
   ligado depois do emparelhamento. Alternativa Shizuku também é suportada
   (provider no manifest).
5. **Ler e agir no ecrã**: lê a estrutura da interface pela acessibilidade;
   quando não chega, OCR embutido (ML Kit) e captura de ecrã para modelo de
   visão. Todas as acções passam por uma única porta de execução, que aplica
   ritmo entre acções, confirmações e registo. Ecrãs que bloqueiam captura
   (pagamentos, senhas) não são lidos: chama o utilizador.
6. **O que pergunta antes**: só três coisas — gastar dinheiro (encomenda/
   pagamento que cobra mesmo; perguntado sempre, e o pagamento em si é feito
   pelo utilizador), fazer uma chamada, e apagar/repor sem volta (desinstalar,
   limpar dados). Enviar mensagens e SMS, publicar, submeter formulários,
   apagar itens individuais e mudar definições nos apps: faz directamente, sem
   perguntar. Login/códigos/senhas de pagamento e escolhas que só o utilizador
   pode fazer: entrega-lhe o telemóvel nessa parte.
7. **Onde ficam os dados**: não há servidor Mika. O que se diz, o conteúdo do
   ecrã e as capturas vão só para o fornecedor de modelo configurado (e, se
   houver grupo/reserva, podem ir para outro fornecedor do grupo após falha).
   Chaves e segredos encriptados com Android Keystore no telemóvel; memória,
   perfil, conversas, registos e uso de tokens ficam no aparelho (backup/
   transferência do Android leva-os, sem as chaves). Verificação de
   actualizações contacta GitHub/espelhos (configurável). O sandbox tem rede
   por omissão (desligável). Canais de mensagens passam pelos servidores
   dessas plataformas (WeChat/Telegram/Discord/Slack), sem servidor de
   retransmissão do Mika.
8. **Aprendizagem com trava**: só aprende de trabalhos julgados «concluídos»
   por um modelo juiz em segundo plano; skills novas entram em experiência e
   só ficam se resultarem. A verificação independente de respostas existe no
   código mas está **desligada no produto** (respostas marcadas «não
   verificadas») — ponto fraco assumido no roadmap.

## Permissões Android pedidas (manifest)

Internet; SMS (receber/ler/enviar); registo de chamadas (ler/escrever);
contactos (ler/escrever); calendário (ler/escrever); localização (precisa,
aproximada e em segundo plano); microfone; câmara; fotos/vídeos/áudio da
galeria; gestão de armazenamento externo total; estatísticas de uso de apps;
escrever definições e definições seguras; ver todos os apps instalados; saúde
(Health Connect: passos, ritmo, sono, distância, calorias, peso, exercício —
ler e alguns escrever); chamadas (ligar, estado do telefone, companheiro de
chamadas, gerir chamadas em curso); notificações; alarmes exactos; arranque
com o telemóvel; instalar pacotes (actualizações); serviços em primeiro plano
(especial, microfone, sincronização); estado da rede; modificar áudio; definir
alarme/temporizador. Serviços especiais: acessibilidade, assistente digital
padrão (interacção por voz), leitura de notificações (opcional), serviço de
chamadas (InCallService), cápsula flutuante/atalho nas definições rápidas.

Na prática: é o conjunto de permissões mais amplo que um app pode pedir — faz
sentido para o que ele promete, e é também o risco central: quem controla o
Mika controla praticamente o telemóvel todo.

## Requisitos

| Item | Requisito |
|---|---|
| Instalar, chat, web, ficheiros | Android 10+ (minSdk 29), sem root |
| Operar apps | Android 12+; **14+ recomendado** (foco próprio do ecrã de fundo, tarefas em paralelo) |
| Sandbox Linux e voz offline | só arm64 |
| Chamadas IA | depende do áudio de chamada do modelo do telemóvel |
| Modelo | um modelo com chamada de ferramentas, por chave, conta ou serviço local |
| Instalação | APK dos Releases do GitHub (fora da Play Store); Play Protect/Samsung podem bloquear por permissões sensíveis |

Idiomas da interface: inglês, chinês simplificado e tradicional, japonês,
coreano, espanhol, **português**, russo, indonésio, turco, vietnamita, árabe,
persa (segue o sistema; muda-se nas definições). Conhecimento de apps/sites em
chinês. Pode falar-se com ele em português; a qualidade depende do modelo.

## Limites e riscos reais

- **Beta inicial, versão 0.1.65**: testado sobretudo num Android 14; outros
  telemóveis/versões podem falhar de formas não vistas; mudanças rápidas e
  possivelmente incompatíveis. Sem garantia (Apache-2.0, «as is»).
- **Depuração sem fio cai**: Android desliga-a ao mudar de Wi-Fi ou reiniciar;
  o Mika tenta religar sozinho (precisa de permissão para modificar definições;
  primeira vez em cada rede pede autorização manual). Alguns telemóveis não a
  trazem — alternativa é iniciar o ajudante por USB/computador.
- **Avisos de segurança nas contas**: operar apps automaticamente pode violar
  os termos deles e gerar aviso ou restrição de login (o projecto cita o
  WeChat; o mesmo tipo de aviso que o Facebook já deu ao Sr. Denzel). Ritmo
  moderado e cuidado com contas importantes.
- **Permissividade**: só pergunta antes de gastar, ligar e apagar sem volta.
  Enviar mensagens, publicar, submeter e apagar itens faz sem perguntar — um
  erro do modelo pode enviar/apagar coisas reais antes de se ver. Tarefas
  remotas/agendadas do dono têm quase os mesmos poderes.
- **Custos do modelo**: app grátis, cérebro pago ao fornecedor (chave, saldo
  OpenRouter, plano ChatGPT/xAI, voz realtime, imagens/vídeos). Tarefas longas
  com muitas capturas gastam muitos tokens; há contagem por dia/fornecedor,
  mas não há tecto de gasto do modelo descrito além de limites próprios da
  leitura de notificações.
- **Privacidade**: ecrã, capturas, notificações lidas, transcrições de
  chamadas e dados do telemóvel vão para o fornecedor de modelo escolhido;
  grupos/reservas podem reencaminhar para outro fornecedor. PIN de desbloqueio
  guardado no telemóvel para tarefas com ecrã bloqueado. Plugins com scripts
  podem ler conversas, memória e chaves.
- **Chamadas**: áudio pode falhar num dos sentidos conforme o telemóvel;
  modo Standard tem atraso de segundos por resposta; persona de chamada só em
  chinês; máximo 10 minutos por chamada IA.
- **Ecrãs protegidos** (pagamento/senha) não são lidos — o utilizador tem de
  intervir; anti-bot pode travar tarefas web; apps com interface desenhada à
  mão dependem de OCR/visão e falham mais.
- **Verificação desligada**: a conferência independente da resposta final
  existe mas está desligada; respostas podem estar erradas sem aviso, embora
  tragam fontes e registo de passos para conferir.
- **Fora da loja**: APK de ~156 MB dos Releases; Play Protect/Samsung Auto
  Blocker podem bloquear a instalação por permissões sensíveis; actualizações
  vêm do GitHub/espelhos (verificadas por pacote/versão/assinatura).
- **Conhecimento centrado na China**: apps/sites chineses dominam o
  conhecimento embutido e vários fornecedores de modelo/voz são chineses;
  funciona com apps globais, mas a experiência mais afinada é a de lá.

## Leitura para o Sr. Denzel

- É, na prática, um primo muito mais completo do Django Automate: mesmo sonho
  (falar e ele faz no telemóvel), com ecrã de fundo, chamadas IA, sandbox,
  mini apps, canais remotos e aprendizagem — e código aberto Apache-2.0, que
  se pode estudar e reutilizar com atribuição (ao contrário do Tasker).
- O preço dessa força é controlo quase total do telemóvel, permissividade alta
  (faz sem perguntar) e dependência de um modelo pago por chave/conta.
- Recomendação mantém-se: não instalar no telemóvel principal com contas
  importantes; se testar, telemóvel secundário, verificação de compatibilidade
  primeiro, modelo barato para começar. Para o Django Automate, o que vale
  estudar é o ecrã virtual de fundo, o conhecimento de apps em texto, as
  skills aprendidas e o replay com tokens — mantendo a regra do Sr. Denzel de
  confirmar antes de acções sensíveis.

Fontes: README.md, docs/features.en.md, docs/models.en.md, docs/modes.en.md,
docs/channels.en.md, docs/faq.en.md, docs/disclaimer.en.md,
docs/dev/architecture.md, app/src/main/AndroidManifest.xml,
app/build.gradle.kts, no commit acima. Análise anterior:
~/workspace/proactivity/2026-12-16-mika/mika-vs-django-automate.md.
