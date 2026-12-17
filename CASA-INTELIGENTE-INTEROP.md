# Mika casa inteligente e interoperabilidade — tipo Alexa

**Data:** 16 Dez 2026, noite. **Ordem do Sr. Denzel:** conectar tudo —
dispositivos da casa, dispositivos próximos, mexer em tudo o que der; o que
não der directamente, fazer remotamente (ex.: Mika ligado ao django via
Tailscale, usar o computador para mexer em coisas). Só código, não compilar.
Nada publicado, contratado nem gasto. Legacy Android 8 e moderno mantidos.

Patch completo (Codex + Legacy + follow-ups/remoto/VPS + esta fase):
`CODEX-LEGACY-FOLLOWUP-SMARTHOME.patch`

## 1. Descoberta de dispositivos próximos — `smarthome/`

- **mDNS/NSD** na rede local: HTTP, HomeKit (`_hap`), Chromecast,
  Spotify Connect, impressoras, AirPlay, Matter, SSH/SMB. Resolve com
  guardas por versão (API 34 muda a resolução), timeout, deduplicação.
- **Bluetooth LE**: só scan (nome, endereço, RSSI, serviços) — nunca
  emparelha nem liga sozinho. Permissões por versão: Android 8–10 pede
  localização + localização do sistema ligada; Android 12+ usa
  `BLUETOOTH_SCAN`.
- **Registo manual** por IP/hostname/MAC (inclui alvo Wake-on-LAN).
- **Registo unificado**: um só modelo de dispositivo (tipo, fonte,
  capacidades, estado conhecido — desconhecido fica desconhecido, nunca
  inventado), deduplicação entre fontes, guardados/renomeados/favoritos
  persistentes encriptados (Keystore AES-GCM); descobertos são efémeros.
- Classificação de tipo por serviço/TXT/UUIDs é pista, não certeza.

## 2. Casa inteligente — `smarthome/providers/`

Protocolos abertos, sem contas cloud de fabricantes:

- **Home Assistant** (REST): listar, ler estado, controlar luzes, tomadas,
  clima, fechaduras, estores, media, sensores. Token do utilizador
  encriptado; HTTP público recusado (token em claro), HTTP só local/tailnet
  com aviso. WebSocket desenhado para depois.
- **MQTT 3.1.1** cliente mínimo próprio (QoS 0/1, TLS opcional): tópicos
  configuráveis, payloads texto ou JSON zigbee2mqtt/Tasmota. Estado exige
  mensagem retained.
- **HTTP genérico**: URLs/templates por acção; presets Tasmota, Shelly
  Gen1/Gen2, ESPHome.
- **Wake-on-LAN**: acordar computadores (precisa BIOS/cabo; enviar não
  prova que acordou — verificar depois).

**Confirmação no tipo da API:** executar acção que altera estado exige
confirmação do dono ligada a dispositivo+acção, uso único, validade curta.
Sem confirmação, recusa sem tocar na rede. Leitura de estado é livre.
Destrancar é risco alto.

Nota de integração: descoberta e providers têm modelos próprios
(`SmartDevice` vs `SmartHomeDevice`, pacotes diferentes, sem colisão); na
fase de compilação liga-se um adaptador entre eles — mapeamento desenhado
em `docs/interop-remoto-django.md`.

## 3. Interoperabilidade remota — `interop/` + `vps-bridge/`

Quando o dispositivo não é alcançável localmente, o pedido vai para um nó
remoto na rede certa (computador via Tailscale ou VPS bridge):

- `smarthome.list`/`smarthome.state` leitura livre;
  `smarthome.action` só com **confirmação do dono assinada** (HMAC, validade
  máx. 15 min, ligada ao pedido exacto). Sem confirmação válida, o nó
  recusa sem tocar no dispositivo.
- Idempotência (repetir não executa duas vezes), TTL, timeout honesto:
  acção sem resposta devolve `task_id` para verificar — nunca reenvia às
  cegas. Resultado com estado antes/depois relido e verificado.
- Executor do nó PC: HTTP local ao Home Assistant com allowlists; nunca
  shell, serviço ou URL vindos da fila. Chave de confirmação, token HA e
  passwords nunca atravessam a bridge.

## 4. Canal Mika ↔ django

Mensagens tipadas (pedido, relatório, pergunta, confirmação, follow-up)
via VPS bridge/Tailscale, autenticadas, com presença/heartbeat e caixa que
não perde mensagens em crash. Confirmações viajam assinadas e só depois de
o dono decidir de facto — nunca auto-aprovadas; assinatura inválida é só
texto. Lado Mika em `interop/DjangoChannel.kt`; lado django em
`vps-bridge/django_client.py` + `DJANGO.md`. Sem segredos no código.

## 5. Ferramentas do agente e comportamento

Camada pronta (`interop/InteropToolApi.kt`): `smart_home` e
`django_channel`, leitura livre, controlo só com confirmação do dono, sem
argumento «confirmed» vindo do modelo. Registo no core desenhado em 11
passos (`docs/interop-remoto-django.md`) — exige compilar/goldens, como
followup/remote. Prompt ganhou secção de casa inteligente: confirmar antes
de trancar/destrancar/ligar/desligar, reportar estado real verificado.

## O que falta / limites honestos

- **Não compilado nem testado em aparelho** (ordem expressa). Testes
  Python da bridge: **23/23 OK**. Testes Kotlin escritos (descoberta 13,
  providers 16), não corridos.
- **Contas de fabricantes** (Alexa/Google Home/Tuya/etc.): fora, só com
  ordem dele — cada uma é conta cloud + termos próprios.
- **Matter/Thread**: descoberta mDNS `_matter` incluída; controlo Matter
  exige stack própria (CHIP) e, para Thread, border router — desenho
  futuro, não código desta fase. Home Assistant já ponteia muito disso.
- Ecrãs de definições/UI de descoberta e pedido de permissões: fase de
  compilação. Adaptador entre os dois modelos de dispositivo idem.
- BLE no Android 8 precisa localização ligada; mDNS só na mesma LAN;
  endereços BLE rodam (privacidade).

## Como testar quando mandar compilar

1. Compilar (Manus), corrigir o que o compilador apontar, correr testes
   Kotlin novos + goldens.
2. Honor Android 8 na rede de casa: descoberta mDNS/BLE, registo manual.
3. Home Assistant local (se houver) ou tomada Tasmota/Shelly por HTTP:
   ler estado, ligar/desligar com confirmação.
4. Wake-on-LAN num computador com cabo.
5. Nó PC via Tailscale + bridge: acção remota com confirmação assinada;
   canal Mika↔django com uma mensagem de ida e volta.
