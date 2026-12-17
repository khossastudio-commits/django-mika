# interop/ — routing remoto + canal Mika↔django

Protocolo, segurança, registo das ferramentas no core e testes:
**`docs/interop-remoto-django.md`** (raiz do projecto). Resumo:

- `InteropProtocol.kt` — tipos `smarthome.list/state/action` e
  `django.message`, confirmação do dono assinada (HMAC-SHA256, scope
  ligado ao pedido exacto), forma canónica igual a `vps-bridge/interop.py`.
- `SmartHomeRouting.kt` — local primeiro (`LocalSmartHomePort`, adaptador
  para `smarthome/` + `smarthome/providers/`); não alcançável ⇒ nó online
  na bridge com a capacidade/rede certa. Leitura livre; controlo só com
  confirmação do dono (assinada no caminho remoto). Timeout de acção
  devolve `task_id` para verificar — nunca reenvia às cegas.
- `DjangoChannel.kt` — mensagens tipadas Mika↔django com presença,
  idempotência, ack e verificação de confirmações (nunca auto-aprovadas).
- `InteropConfig.kt` — device_id do django, rede local e chave de
  confirmação encriptada (Keystore). A chave é do dono, separada do token
  da bridge, e nunca atravessa a bridge.
- `InteropToolApi.kt` — ferramentas `smart_home`/`django_channel` prontas
  a registar no core (passos no doc; exige compilar/goldens).

Lado servidor/nó/django: `vps-bridge/` (`interop.py`, `server.py`,
`smarthome_executor.py`, `pc_client.py serve`, `django_client.py`).
