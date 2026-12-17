# smarthome — descoberta de dispositivos próximos + registo unificado

Descobre aparelhos na rede local (mDNS) e por Bluetooth LE, aceita registo
manual (IP/hostname/MAC Wake-on-LAN) e junta tudo num modelo único
(`SmartDevice`) com deduplicação. **Só descoberta e registo**: comandar
aparelhos é dos providers (Home Assistant/MQTT/HTTP) e decidir a rota é do
routing — as interfaces para os dois estão em `SmartHomeInterfaces.kt`.

Nada aqui compila sozinho nem foi compilado nesta fase (ordem: só código).
minSdk 26 (Android 8 Legacy) e moderno, com guardas de API.

## Ficheiros

| Ficheiro | O quê |
|---|---|
| `SmartDevice.kt` | Modelo unificado: tipo (luz/tomada/termóstato/fechadura/câmara/coluna/TV/computador/impressora/sensor/desconhecido), fonte (mdns/ble/manual/homeassistant/mqtt/http), endereço, capacidades (ligar_desligar→`POWER`, brilho, cor, temperatura, trancar, estado, media, wake), estado conhecido, última vez visto, id estável. |
| `DeviceClassifier.kt` | Puro: tipo+capacidades a partir do serviço mDNS, TXT (categoria HomeKit `ci`, modelo Cast), UUIDs BLE e pistas óbvias no nome. Sem sinal claro → `UNKNOWN` só com estado. |
| `DeviceDeduplication.kt` | Puro: o mesmo aparelho visto por várias fontes aparece uma vez (MAC/BT/providerRef/instância mDNS/host+nome/host+porta). Guardado/renomeado ganha no nome; estado/lastSeen da vista mais fresca. |
| `SmartHomeInterfaces.kt` | Contratos: `DeviceDiscoverySource`, `SmartHomeProvider`, `SmartHomeRouter`, comandos (`SmartCommand`), risco/confirmação (`smartCommandRisk`, `SmartHomeConfirmer`), resultados honestos (`NotConfigured`, `Unsupported`, …). |
| `SmartDeviceStore.kt` | Guardados persistentes encriptados (AES-GCM, chave no Android Keystore, alias `mika-smarthome-devices`, escrita atómica — padrão de `remote/`). |
| `SmartDeviceRegistry.kt` | Registo unificado: guardados + descobertos efémeros deduplicados (`StateFlow`), `find` por id/nome, registo manual, guardar/renomear/favorito. |
| `MdnsDiscovery.kt` | mDNS/NSD: `_http`, `_hap` (HomeKit), `_googlecast`, `_spotify-connect`, `_ipp`/`_printer`, `_airplay`, `_matter`, `_ssh`/`_smb`. Resolve com guarda API 34, MulticastLock, timeout. |
| `BleDiscovery.kt` | Scan BLE só de descoberta: nome anunciado, endereço, RSSI, serviços anunciados. **Nunca emparelha nem liga.** |
| `SmartHomePermissions.kt` | Permissões por versão + explicações em português. |
| `WakeOnLan.kt` | Pacote mágico UDP (portas 9 e 7, broadcast). Enviar ≠ acordou: verificar depois. |
| `app/src/test/.../smarthome/SmartHomeDiscoveryTest.kt` | Testes puros: classificação, deduplicação, id estável, MAC/WoL, permissões por SDK, risco, store encriptado. |

## Como funciona

```kotlin
val registry = SmartDeviceRegistry.create(context)

// Descobrir (só quando o utilizador pede — nunca no arranque):
when (val r = MdnsDiscovery(context).discover()) {
    is DiscoveryResult.Found -> registry.ingestDiscovery(r.devices)
    is DiscoveryResult.PermissionMissing -> /* pedir r.permissions, mostrar r.explanationPt */
    is DiscoveryResult.Unavailable -> /* mostrar r.reasonPt */
    is DiscoveryResult.Failed -> /* reportar r.error */
}
BleDiscovery(context).discover() // idem

registry.devices.collect { devices -> /* UI/agente: lista sem duplicados */ }

// Manual / Wake-on-LAN:
val pc = registry.addManual("PC do escritório", host = "192.168.1.50",
    macAddress = "AA:BB:CC:DD:EE:FF", type = SmartDeviceType.COMPUTER)
registry.rename(pc.id, "PC"); registry.setFavourite(pc.id, true)
```

- **Guardados vs efémeros**: descobertos vivem só em memória e somem com o
  processo. Só fica em disco (encriptado) o que o utilizador guardar,
  renomear, favoritar ou registar à mão. A lista de aparelhos da casa é um
  mapa da casa — por isso encriptada mesmo sendo "só metadados".
- **Id estável**: MAC > endereço BT > providerRef > instância mDNS >
  host:porta. O mesmo aparelho redescoberto mantém o id; renomes/favoritos
  sobrevivem a scans.
- **Estado conhecido**: campo `null` = desconhecido. Nunca assumir
  "desligado" por silêncio; estado guardado pode estar velho — olhar para
  `lastSeenMs` e refrescar via provider antes de afirmar.
- **Sem segredos no modelo**: tokens de providers ficam nos providers;
  aqui só `providerRef` opaco (entity_id, tópico MQTT…).

## Confirmações (regra do projecto)

Comandos sensíveis exigem confirmação nova do utilizador, via
`SmartHomeConfirmer` — sem quem pergunte, não executa; o agente nunca se
confirma a si próprio (não há flag "confirmed"). `smartCommandRisk` decide:
destrancar, desligar câmara/fechadura/termóstato e Wake-on-LAN confirmam
sempre; leitura e reversíveis (ligar luz, brilho, play) vão directos.
Follow-up/aprovação antiga não contam como confirmação.

## Permissões

Declaradas no `AndroidManifest.xml` (bloco `smarthome`), só as necessárias:

| Permissão | Quando | Tipo |
|---|---|---|
| `CHANGE_WIFI_MULTICAST_STATE` | MulticastLock do mDNS | Normal (instalação) |
| `BLUETOOTH` + `BLUETOOTH_ADMIN` (`maxSdkVersion=30`) | BLE Android 8–11 | Normais |
| `ACCESS_FINE_LOCATION` (já existia na app) | Scan BLE Android 8–11 | Runtime, só ao procurar |
| `BLUETOOTH_SCAN` (`neverForLocation`) | Scan BLE Android 12+ | Runtime, só ao procurar |
| `BLUETOOTH_CONNECT` | Nomes BLE Android 12+ / ligações futuras com confirmação | Runtime |
| `uses-feature bluetooth_le required=false` | Instala sem BLE na mesma | — |

mDNS não precisa de permissão runtime em nenhuma versão suportada.

## Limites honestos

- **Android 8–11 + BLE**: o scan exige permissão de localização **e**
  localização do sistema ligada; com localização desligada o Android devolve
  zero resultados sem erro. O código detecta e explica (`Unavailable`), mas
  não há volta a dar — é regra do Android. O Mika não guarda localização.
- **Android 12+ + BLE**: `BLUETOOTH_SCAN` com `neverForLocation` — não
  derivamos localização dos scans. Sem `BLUETOOTH_CONNECT`, o nome vem do
  anúncio (chega para descoberta).
- **Endereços BLE rodam**: muitos aparelhos mudam o endereço por privacidade;
  um id `ble:…` pode não ser o mesmo amanhã. Guardar por BLE só para
  aparelhos de endereço fixo; o resto é efémero por desenho.
- **Scans BLE frequentes são estrangulados** pelo Android (~5 arranques/30 s
  → `SCAN_FAILED_SCANNING_TOO_FREQUENTLY`); o erro é traduzido para PT.
- **mDNS só na mesma rede**: telemóvel e aparelhos na mesma Wi-Fi/LAN;
  routers com "isolamento de clientes"/AP isolation escondem tudo; VLANs e
  redes de convidados também. MulticastLock ajuda, não faz milagres.
- **Classificação é pista, não verdade**: `_http._tcp` sem TXT conclusivo
  fica `UNKNOWN`. Providers com dados reais (Home Assistant/MQTT) ganham na
  deduplicação. Matter/HomeKit aqui são só descoberta — comandar exige
  provider próprio (comissionamento/credenciais), fora deste pacote.
- **Wake-on-LAN**: precisa de WoL activo na BIOS/placa, normalmente cabo de
  rede, e telemóvel na mesma LAN. Pacote enviado não prova que acordou —
  verificar (ping/estado) e reportar o que se viu.
- **Desinstalar a app** destrói a chave do Keystore e com ela os guardados.
- **Nada compilado/testado em aparelho nesta fase**: NSD/BLE só se provam no
  telemóvel real (Honor Android 8 + um moderno), na rede de casa.

## Para os outros agentes

- **Providers**: implementar `SmartHomeProvider` (descobrir já em
  `SmartDevice` com `providerRef`, `refreshState`, `execute` só depois da
  confirmação do routing; sem token → `NotConfigured`, nunca fingir).
  Despejar descobertas com `registry.ingestDiscovery(...)`.
- **Routing**: implementar `SmartHomeRouter` sobre `SmartDeviceRegistry` +
  providers registados; aplicar `smartCommandRisk` + `SmartHomeConfirmer`
  antes de `execute`; Wake-on-LAN pode ser servido localmente por
  `WakeOnLan.wake(device)` após confirmação. Registar a ferramenta no core
  e ecrã de definições ficam para a fase de compilação (como em
  followup/remote/vpsbridge).
