# Casa inteligente — providers por protocolos abertos

Providers para controlar dispositivos da casa **sem contas cloud de
fabricantes**: Home Assistant (REST), MQTT, HTTP genérico (Tasmota/Shelly/
ESPHome/DIY) e Wake-on-LAN. Tudo fala com equipamento do utilizador, na
rede dele (LAN/tailnet) ou com o servidor dele (HA/broker com TLS).

Estado: código escrito, **não compilado nem testado em aparelho** (ordem:
só código). Testes unitários puros em
`app/src/test/java/com/wangzan101/mika/smarthome/providers/`.

## Contrato comum (`SmartHomeProvider.kt`)

```kotlin
interface SmartHomeProvider {
    val providerId: String            // id desta configuração, ex. "ha-casa"
    val displayName: String
    val kind: SmartProviderKind       // HOME_ASSISTANT | MQTT | HTTP_GENERIC | WAKE_ON_LAN
    fun securityWarnings(): List<String>
    suspend fun listDevices(): List<SmartHomeDevice>          // leitura livre
    suspend fun readState(deviceId: String): SmartHomeState   // leitura livre
    suspend fun execute(deviceId: String, action: SmartHomeAction,
                        confirmation: UserConfirmation?): SmartHomeOutcome
}
```

- `SmartHomeDevice(id, providerId, name, kind, capabilities, room, available)`
  — `id` é o id **dentro do provider** (entity_id no HA, id configurado nos
  outros). Quem regista globalmente qualifica com `providerId`.
- `SmartHomeState` — campos null = desconhecido (nunca inventado: WoL não
  sabe se o PC ligou; sensor sem valor não vira 0).
- `SmartHomeAction` — `TurnOn/TurnOff/Toggle`, `SetBrightness(%)`,
  `SetColor(RgbColor)`, `SetColorTemperature(K)`, `SetTargetTemperature(°C)`,
  `Lock/Unlock` (Unlock = `highRisk`), `OpenCover/CloseCover/
  SetCoverPosition(%)`, `MediaPlay/Pause/Stop/Next/Previous`,
  `SetVolume(%)`, `Wake`. Valores validados no construtor.
- `SmartHomeOutcome` — `Completed(state?)`, `ConfirmationRequired(request)`,
  `ConfirmationDenied`, `Invalid`, `Unsupported`, `Failed(error, kind)`.
  Acção que o provider/dispositivo não sabe fazer devolve `Unsupported`
  sem tocar na rede.

### Confirmação (regra dura, como em `remote/`)

Toda a acção que altera estado exige um `UserConfirmation`: token ligado a
provider+dispositivo+acção exacta, prazo de 2 minutos, **uso único**
(replay recusado). Sem token / token errado / expirado / já usado →
`ConfirmationRequired` e **nada acontece na rede**. Não há flag
"confirmed" para o agente pôr a true.

Caminho recomendado (UI/agente nunca tocam no token):

```kotlin
val outcome = provider.executeConfirmed(device, SmartHomeAction.TurnOn, confirmer)
// confirmer: SmartHomeConfirmer — pergunta ao utilizador (diálogo/AskPort).
// Sem confirmer → ConfirmationRequired. Recusa → ConfirmationDenied.
```

O pedido de confirmação (`SmartConfirmationRequest`) traz `summary` em
português («Destrancar Porta») e `highRisk` para a UI avisar com mais força.

### Segredos (`SmartHomeSecrets.kt`)

Token HA, password MQTT e headers de autenticação HTTP guardam-se em
`SmartHomeSecretStore`: AES-GCM com chave no Android Keystore (alias
`mika-smarthome`, mesmo padrão de `vpsbridge/`/`remote/`). Chaves:
`ha:<configId>:token`, `mqtt:<configId>:password`,
`http:<configId>:header:<nome>`. Os providers recebem o segredo já
desencriptado na configuração, no momento de ligar; nunca vai para logs
nem mensagens de erro. Desinstalar a app destrói a chave e os segredos.

## Home Assistant (`HomeAssistantProvider.kt`)

REST oficial com **long-lived access token** do utilizador:

1. No HA: perfil do utilizador → Segurança → «Tokens de acesso de longa
   duração» → criar token (ex.: nome «Mika») e colar na app.
2. URL: `http://homeassistant.local:8123` (casa) ou HTTPS do utilizador.
   HTTP só é aceite em rede local/tailnet/loopback e gera aviso
   (`securityWarnings()`); HTTP para endereço público é **recusado** —
   o token iria em claro pela internet.

Endpoints: `GET /api/states`, `GET /api/states/<entity_id>`,
`POST /api/services/<domain>/<service>`. Domains mapeados: `light`
(ligar/brilho/cor/temperatura de cor), `switch`, `climate`
(ligar/desligar/temperatura alvo), `lock` (trancar/destrancar),
`cover` (abrir/fechar/posição; ligar=abrir), `media_player`
(play/pause/stop/faixas/volume), `sensor` e `binary_sensor` (só leitura).
Outros domains são ignorados na listagem v1. `Toggle` não é mapeado para
media_player (lá toggle é play/pause) nem climate (sem toggle fiável).
Erros honestos: 401/403 = token recusado, 404 = entidade inexistente,
timeout/rede com mensagem própria. Depois de executar, relê o estado.

**WebSocket — desenhado, não implementado** (REST chega para v1; polling
de `readState` quando for preciso): `ws(s)://<host>/api/websocket`,
auth `{"type":"auth","access_token":…}`, `subscribe_events` com
`event_type:"state_changed"`, ids incrementais por pedido com correlação
de respostas, ping/pong do protocolo, reconexão com backoff exponencial
+ jitter e re-subscrição. Entraria como fonte de eventos ao lado deste
provider, sem mudar a interface.

## MQTT (`MqttWire.kt` + `MqttProvider.kt`)

Cliente MQTT 3.1.1 mínimo escrito à mão sobre socket (sem biblioteca
nova): CONNECT (clean session, utilizador/password), PUBLISH QoS 0/1
(QoS 1 espera PUBACK), SUBSCRIBE QoS 0/1, PINGREQ, DISCONNECT. TLS
opcional (porta 8883) com verificação de hostname e trust do sistema —
certificado auto-assinado sem CA instalada no Android é recusado, sem
bypass. Sem QoS 2, sem sessão persistente, sem MQTT 5.

Modelo v1, deliberado:

- dispositivos **configurados pelo utilizador** (`MqttDeviceConfig`:
  tópico de comando, tópico de estado, payloads ON/OFF, template de
  brilho, payloads de fechadura). Sem descoberta automática MQTT na v1.
- cada operação abre uma **ligação curta** (CONNECT → publicar/subscrever
  → DISCONNECT). Ler estado subscreve o tópico de estado e espera a
  primeira mensagem: na prática exige estado **retained** no broker
  (Tasmota/zigbee2mqtt publicam assim por omissão). Sem mensagem dentro
  do prazo, a leitura falha com timeout e explica porquê.
- payloads de estado: texto simples (ON/OFF/LOCKED…) ou JSON estilo
  zigbee2mqtt/Tasmota (`{"state":"ON","brightness":254,"color":{...},
  "color_temp":370}` — mireds convertidos para Kelvin).
- acções: ligar/desligar/alternar (alternar lê o estado primeiro; estado
  desconhecido → recusa, não alterna às cegas), brilho, trancar/
  destrancar. Cor/temperatura/media via MQTT: fora da v1 →
  `Unsupported` (o Home Assistant cobre).

Exemplo zigbee2mqtt:

```kotlin
MqttDeviceConfig(
    id = "lamp-sala", name = "Lâmpada da sala", kind = LIGHT,
    commandTopic = "zigbee2mqtt/lamp-sala/set",
    stateTopic = "zigbee2mqtt/lamp-sala",
    onPayload = "{\"state\":\"ON\"}", offPayload = "{\"state\":\"OFF\"}",
    brightnessPayloadTemplate = "{\"brightness\":{value}}", brightnessMax = 254,
)
```

Exemplo Tasmota MQTT: `commandTopic="cmnd/tomada/POWER"`,
`stateTopic="stat/tomada/POWER"`, payloads `ON`/`OFF`.

Avisos automáticos: broker público sem TLS; password sem TLS.

## HTTP genérico (`HttpGenericProvider.kt`)

URLs configuráveis por acção (`on`/`off`/`status`/`brightness`/`lock`/
`unlock`), método GET/POST/PUT/PATCH, headers e body com placeholders
`{value}`/`{percent}` (brilho 0..100). Estado interpretado por
`HttpStatusRule`: chave JSON + valor de ligado, ou substrings
on/off (off verificado primeiro).

Presets sem credenciais — só trocar o host, tudo editável depois:

| Preset | Ligar | Estado |
|---|---|---|
| `HttpPresets.tasmota(id, nome, host, relay)` | `GET /cm?cmnd=Power%20On` | `{"POWER":"ON"}` (+ Dimmer) |
| `HttpPresets.shellyGen1(id, nome, host, canal, kind)` | `GET /relay/0?turn=on` (ou `/light/0`) | `{"ison":true}` (+ brightness) |
| `HttpPresets.shellyGen2(id, nome, host, canal)` | `GET /rpc/Switch.Set?id=0&on=true` | `{"output":true}` |
| `HttpPresets.espHomeSwitch(id, nome, host, objectId)` | `POST /switch/<id>/turn_on` | `{"state":"ON"}` |

Se o aparelho tiver password (Tasmota/Shelly), o header/URL de auth deve
vir do `SmartHomeSecretStore`, nunca escrito no código. HTTP para
endereço público e `Authorization` sobre HTTP geram aviso.

## Wake-on-LAN (`WakeOnLanProvider.kt`)

Magic packet UDP broadcast (6×0xFF + MAC×16 = 102 bytes; +6 com SecureOn),
3 envios espaçados, porta 9 por omissão, broadcast configurável
(`255.255.255.255` ou dirigido, ex. `192.168.1.255`). MAC validado
(formatos `AA:BB:…`, `AA-BB-…`, `AABB…`; broadcast/multicast recusados).

Limites: só acorda (desligar → `Unsupported`), não confirma estado
(`readState` devolve desconhecido), só na mesma LAN (broadcast não
atravessa router/VPN sem relé), exige WoL activo na BIOS/UEFI e na placa
de rede, PC ligado à corrente. Acordar também exige confirmação.

## Integração (para o registo/descoberta em `smarthome/`)

Este pacote é autónomo: não importa nada de `smarthome/` (só reutiliza
`classifyRemoteAddress` de `remote/` e `KeystoreKeyCipher` de `settings/`).
Para integrar:

1. Construir providers a partir da configuração guardada + segredos do
   `SmartHomeSecretStore` (ex.: `HomeAssistantConfig(id, baseUrl,
   token = store.secret(SmartHomeSecretKeys.homeAssistantToken(id))!!)`).
2. `listDevices()`/`readState()` são leitura livre — pode chamar para
   descoberta e refrescar estado sem perguntar.
3. Executar **só** via `executeConfirmed(device, action, confirmer)`,
   com o confirmer ligado à UI/AskPort. Nunca cunhar `UserConfirmation`
   no agente.
4. Mostrar `securityWarnings()` nas definições do provider.
5. Mapear `SmartHomeDevice/SmartHomeState/SmartHomeAction` para os tipos
   do registo; qualificar ids com `providerId`.

Falta (fora desta peça): ecrãs de definições, registo da ferramenta no
core, descoberta (mDNS/SSDP), WebSocket HA, subscrição MQTT permanente,
backup dos segredos.

## Segurança — resumo

- Sem contas cloud de fabricantes; só equipamento/servidores do utilizador.
- Segredos encriptados no Keystore; nunca em logs/erros/código.
- Confirmação do utilizador em código para tudo o que altera estado;
  destrancar assinalado `highRisk`.
- HTTP em claro só local e com aviso; token HA nunca por HTTP público;
  MQTT com TLS disponível e avisos quando falta.
- Timeouts em todas as operações; erros dizem o que falhou (auth, rede,
  timeout, protocolo) sem expor segredos.
