# Mika — ecrã de definições «Computadores e casa»

**Data:** 16 Dez 2026, noite. **Ordem do Sr. Denzel:** «Sim faça» — o ecrã
de definições para registar dispositivos remotos, que faltava. Só código:
nada compilado, publicado nem gasto. Android 8 Legacy (minSdk 26) e moderno
mantidos; estilo visual existente (PageScaffold, GroupCard, ListRow,
MikaButton/MikaTextField/MikaDialog, SegmentedControl).

Patch completo (todas as fases até aqui):
`CODEX-LEGACY-FOLLOWUP-SMARTHOME-AGENT-SSH-SETTINGS.patch`

## Onde fica

Definições → **Computadores e casa** (entrada nova no cartão «remoto» da
página principal das Definições, também encontrável na pesquisa das
Definições). Quatro separadores: **Computadores · Ponte VPS · Casa
inteligente · Follow-ups**. Voltar segue a tabela de navegação existente
(pai = página principal das Definições).

## 1. Computadores (SSH)

- Lista dos registados: nome, `utilizador@endereço:porta`, estado da última
  ligação (Não testado / Alcançável / Inalcançável / Ligado / Autenticação
  falhou / Host key mudou) e hora da última verificação.
- **Adicionar/editar/remover** com validação (nome, endereço sem esquema,
  porta 1–65535, utilizador; nome duplicado recusado). Remover pede
  confirmação. Editar tem regras de segurança no store
  (`RemoteDeviceStore.edit`): mudar endereço/porta desfixa a host key e
  limpa o estado; trocar para password exige password nova; trocar para
  chave gera par novo; manter chave mantém o par.
- **Fluxo de primeira ligação em 3 passos visíveis:** 1) Testar ligação
  (alcance + banner SSH, sem enviar segredo); 2) Ligar e verificar —
  executa `hostname` (leitura inofensiva) e, na primeira vez, mostra o
  **fingerprint da host key em diálogo para aceitar/recusar** antes de
  qualquer credencial sair; recusar aborta; 3) autenticação aceite fica
  assinalada. Aviso visível se o endereço for público (SSH exposto).
- **Chave pública** mostrada com ajuda (`~/.ssh/authorized_keys`), botões
  **Copiar** e **Partilhar**. A privada nunca sai do telemóvel.
- **Esquecer host key** e **Gerar chave nova**, ambos com confirmação e
  explicação das consequências.
- **Actividade recente:** auditoria local encriptada (dispositivo, comando
  redigido, resultado, exit code, hora) — sem segredos nem output.
- Password SSH: campo secreto, guardada encriptada, nunca mostrada depois;
  deixar vazio ao editar mantém a guardada.

## 2. Ponte VPS

- URL https, id do telemóvel e token (campo secreto, encriptado, nunca
  mostrado; vazio mantém o guardado). Validação da URL/token existente.
- **Guardar** agenda o heartbeat (~15 min); **Testar heartbeat** faz
  heartbeat real e lista os dispositivos da ponte com online/offline.
- **Remover token** com confirmação; cancela o heartbeat.

## 3. Casa inteligente

- **Descobrir dispositivos próximos:** mDNS + Bluetooth LE em paralelo
  (só scan; pede permissões runtime quando faltam — localização no
  Android 8–11, BLUETOOTH_SCAN no 12+; erros/permissões mostrados tal
  como são). Nada é emparelhado nem ligado sem confirmação.
- Lista unificada guardados/descobertos com tipo, fonte e endereço;
  detalhe com **Guardar dispositivo**, **Favorito**, **Renomear** e
  **Remover** (com confirmação).
- **Adicionar manualmente** por nome + IP/host e/ou MAC (Wake-on-LAN),
  com a validação existente.
- **Home Assistant:** URL + token de longa duração (secreto, encriptado,
  nunca mostrado; vazio mantém). «Guardar e testar» grava, liga de facto
  e conta as entidades; avisos de HTTP local mostrados. Remover apaga
  endereço + token, com confirmação.
- **MQTT:** broker (host/porta/utilizador/password secreta/TLS), «Guardar
  e testar» valida e, havendo dispositivo com tópico de estado, lê estado
  real do broker. Dispositivos MQTT: adicionar (nome, tópicos de
  comando/estado, payloads ligar/desligar) e remover com confirmação.
  Configuração não-secreta nova em `SmartHomeConfigStore`; segredos só em
  `SmartHomeSecretStore` (Keystore).
- Controlar aparelhos (ligar/desligar/trancar) continua nas ferramentas
  do agente com confirmação do dono — este ecrã gere registo e ligação.

## 4. Follow-ups

- Lista dos abertos: assunto, tipo (À espera de resposta / Prazo /
  Verificação), hora de disparo, prazo real e tentativas; detalhe e
  último relatório ao tocar.
- **Marcar resolvido** e **Cancelar follow-up** (com confirmação).
- **Horas de descanso** editáveis (ligar/desligar, início/fim HH:MM com
  validação); prazos reais continuam a disparar a tempo.

## Textos e testes

- 128 strings novas em português (`values-pt/strings_remote_hub.xml`) e
  inglês (`values/…`); restantes línguas caem para inglês até tradução
  (como já acontecia com as strings Codex — MissingTranslation no lint).
- Testes novos escritos, **não executados** (ordem: só código):
  edição/rotação no store remoto (manter chave/pin, desfixar ao mudar
  destino, duplicados, transições de autenticação) e navegação
  (RemoteHub volta à página principal).

## Limites honestos

- **Não compilado nem testado em aparelho.** Sintaxe revista à mão,
  referências de strings verificadas por script, `git diff --check`
  limpo. Ao compilar podem aparecer erros de tipos Compose para corrigir.
- Sem controlo directo de aparelhos da casa neste ecrã (por desenho:
  confirmação do dono nas ferramentas do agente).
- MQTT: teste de broker sem dispositivo com tópico de estado só valida
  configuração; payloads de fechadura/brilho configuram-se por código.
- Backup dos novos ficheiros de configuração ainda não ligado ao
  BackupEngine (como os restantes desta série).

## Guião de teste (quando mandar compilar)

1. Compilar (Manus), corrigir o que o compilador apontar, correr
   `:app:testDebugUnitTest --tests "*remote*" --tests "*SettingsNavigation*"`.
2. Honor Android 8: Definições → Computadores e casa → adicionar o PC
   (IP Tailscale 100.x, utilizador), copiar chave pública para
   `~/.ssh/authorized_keys` no PC.
3. Testar ligação → banner OpenSSH; Ligar e verificar → diálogo de
   fingerprint (comparar com `ssh-keygen -lf` no PC), aceitar → hostname
   mostrado, 3 passos com ✓. Recusar uma vez num registo novo → não liga.
4. Editar o endereço → host key desfixada e estado limpo; remover com
   confirmação. Gerar chave nova → pública muda.
5. Ponte VPS: guardar URL/token, testar heartbeat, ver dispositivos;
   remover token → heartbeat pára.
6. Casa: descobrir na rede de casa (mDNS/BLE com permissões), guardar um
   dispositivo, renomear, favorito, remover. HA/MQTT: guardar e testar
   com token/password reais; confirmar que o segredo não volta a aparecer.
7. Follow-ups: criar um pela conversa, vê-lo na lista, cancelar com
   confirmação; mudar horas de descanso e guardar.
