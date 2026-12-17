# Django Mika 2.0 v76 — «Sim, ativa tudo»

Código apenas, **não compilado nem testado no Honor**. versionCode 76, versionName 2.0, minSdk 26.
Patch cumulativo: `DJANGO-MIKA-2-V76.patch` (sem `*.patch`/`*.apk` dentro).

## 1. Memória persistente de preferências — causa encontrada e corrigida

O Mika dizia «Não consegui salvar essa preferência para conversas futuras» porque o
sistema de memória **rejeitava sistematicamente preferências em português**:

- O detector de «detalhes não ditos» tratava cada palavra latina com ≥3 letras como
  detalhe inventado (desenhado para chinês). Uma paráfrase PT («Prefere ser tratado
  por Sr. …») era classificada como inferida e recusada, e o interruptor de
  inferência nunca foi ligado na app (sem UI).
- A validação do perfil rejeitava frases com mais de um ponto — «Sr. Denzel.» tem dois.
- Escrita em disco ignorava falha do rename atómico: parecia guardado, após reinício
  desaparecia.
- O frontdesk (conversa normal) nunca via o perfil; o perfil não era editável no
  ecrã Memória nem limpo no «apagar tudo».

Corrigido: detector só sinaliza códigos/siglas/nomes próprios em línguas latinas
(comportamento chinês intacto), comparação sem diacríticos; escrita verificada com
leitura de volta e erro honesto (`verified:true` só após confirmar); perfil sempre
injectado em cada conversa (frontdesk + tarefa); secção «Preferências do perfil»
editável/apagável no ecrã Memória; prompts mandam guardar forma de tratamento,
nome, localização e idioma ditos em conversa, mesmo sem a palavra «lembra».
Nenhum dado pessoal hardcoded — sem nada guardado, nada é assumido.
Limites: perfil máx. 20 entradas × 160 caracteres, texto simples por desenho
existente (backup/migração), depende de o modelo chamar a ferramenta ou da
extracção automática reconhecer a preferência.

## 2. Conectores Google/Facebook guiados

Já existia: OAuth Google PKCE loopback, client ID nas definições, scopes mínimos
(`gmail.readonly/compose/send`, `drive.file`, `calendar.events`), tokens
AES-GCM/KeyStore, Facebook Graph API v21 com token validado, confirmação antes de
enviar/publicar (intacta). Faltava o client ID dele — por isso «precisam de
configuração»; o Gmail por MCP é outro caminho e o ecrã agora diz isso.

Novo em Definições → Conectores:
- Estado real por conector (Gmail/Drive/Calendário/Facebook): Ligado / Por
  configurar / Pronto para ligar / Desligado / Erro, com detalhe e último erro real
  guardado encriptado.
- Guia Google em 6 passos PT com botões para as páginas certas do Cloud Console.
  Credencial tipo **«Aplicação de computador» (Desktop app)** — é o que o código
  espera (loopback PKCE); Android/Web não serve. Limites escritos no ecrã: modo de
  teste expira ~7 dias, só utilizadores de teste, Drive só vê ficheiros do app
  (`drive.file`), publicar exige verificação Google.
- Validação do client ID (apanhar email ou client secret colados por engano).
- Botão «Testar ligação» real por serviço (perfil Gmail, utilizador Drive,
  calendário principal; Facebook `/me` + páginas), automático após ligar.
- Facebook guiado e honesto: criar app Meta → token no Graph API Explorer
  (`pages_show_list`/`pages_manage_posts`) → colar e validar. Publicar exige app
  review (admin em modo dev publica nas próprias páginas); token do Explorer
  1–2 h, longa duração ~60 dias. **Sem login por password, sem scraping.**

### Passos do Sr. Denzel (só ele — contas dele, ~10 min)
Google: guia no ecrã → criar projecto «Django Mika» (grátis) → activar Gmail/
Drive/Calendar APIs → consentimento Externo + email dele como utilizador de teste
→ credencial OAuth «Aplicação de computador» → colar client ID no Mika → Ligar
conta Google → aceitar no navegador. Expira ~7 dias em modo teste: repetir só o
Ligar (client ID fica guardado).
Facebook (opcional): developers.facebook.com → criar app → Facebook Login →
Graph API Explorer → token com `pages_show_list` (+`pages_manage_posts`) → colar
no Mika → Validar. Recolar quando expirar.

## 3. Ecrã «Activar tudo» (Definições → Activar tudo)

Um só ecrã, «X de Y activos», re-verificação automática ao voltar
(`LifecycleResumeEffect`). Nada activado às escondidas — botões só abrem
definições/diálogos do sistema; quem concede é o utilizador.

| Item | Estado real | Botão |
|---|---|---|
| Acessibilidade | a correr / ligada-mas-parada («Parcial») / desligada | Definições de acessibilidade |
| Notificações | `areNotificationsEnabled` (+ runtime só API 33+) | definições da app |
| Cápsula | depende da acessibilidade (desenha via `TYPE_ACCESSIBILITY_OVERLAY`; `canDrawOverlays` mostrado no detalhe, não é requisito — pedir essa permissão seria desonesto) | acessibilidade / página da cápsula |
| Bateria | `isIgnoringBatteryOptimizations` + background restringido | diálogo do sistema → lista → app |
| Arranque EMUI | **não verificável por API** — «Verificar à mão», fora da contagem, só Huawei/Honor; tenta actividades Huawei conhecidas, fallback com caminho manual | Gestão de arranque |
| Localização | permissão precisa/aproximada + GPS ligado | pedido runtime / definições de localização |
| Microfone | `RECORD_AUDIO` | pedido runtime |

Declarada `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` no manifesto (sem ela o diálogo
directo não abre; quem concede continua a ser o utilizador).

### Passos no Honor (depois de compilar/instalar a v76)
1. Definições › **Activar tudo**.
2. Acessibilidade › Django Mika › Activar/Permitir › voltar (re-verifica sozinho;
   a cápsula vem com isto — não procurar «desenhar sobre outras apps»).
3. Notificações › activar. 4. Bateria › Permitir/Não optimizar.
5. Arranque automático (EMUI) › permitir os três interruptores (se não abrir,
   caminho manual escrito no item: Definições › Bateria › Gestão de arranque).
   Sem isto o EMUI pode fechar a app mesmo sem optimização de bateria.
6. Localização › Permitir › Precisa (+ ligar GPS). 7. Microfone › Permitir.

## 4. Shell/telefone honesto no Android 8

Cartão no fim do «Activar tudo» + linha no cartão Legacy, por versão: **API <30**
«não há shell/helper, Depuração sem fio só chegou no Android 11, não procure
emparelhar»; **API 30** existe mas o helper pede 12+, não emparelhar; **31+**
estado real do helper. Controlo no Android 8 = acessibilidade Legacy na tela real
(v75). Nada manda verificar Wireless debugging abaixo de API 30.

## Verificação feita sem compilar
XML válido, paridade PT/EN, referências de strings/ícones existentes, assinaturas
conferidas, lógica do detector simulada. Testes novos escritos (memória de
preferências, ConnectorSetup, ActivateAll) **não executados** — correm na próxima
compilação. Na compilação: regenerar goldens de prompt se os prompts mudados o
exigirem (`:core:test --tests '*PromptSurface*' -PupdateSnapshots`).
