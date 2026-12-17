# Canal Mika ↔ django (lado django)

O django e o Mika falam através da VPS bridge: cada um anuncia presença,
deixa mensagens tipadas na fila do outro e recolhe as suas. Nenhum dos
lados abre portas — os dois ligam para fora, para a bridge (funciona
igual com o django numa máquina da tailnet). Protocolo completo e
segurança em `docs/interop-remoto-django.md` na raiz do Mika.

## Configuração (ambiente, nunca no código)

```bash
export VPS_BRIDGE_URL=https://ponte.exemplo.com
export VPS_BRIDGE_TOKEN=<redacted>
export DJANGO_DEVICE_ID=django          # omissão
export MIKA_DEVICE_ID=telemovel         # omissão
# Só para emitir/verificar confirmações do dono:
export MIKA_CONFIRMATION_KEY=<chave gerada pelo dono, ≥32 caracteres>
```

A chave de confirmação é a mesma no Mika (guardada encriptada), no
django e nos nós PC que verificam acções. É separada do token da bridge
e nunca atravessa a bridge.

## Uso

```bash
python3 django_client.py heartbeat
python3 django_client.py devices
python3 django_client.py send report "Backup" "Terminou às 03:00."
python3 django_client.py send followup "Resposta da ANJE" "Verificar em 3 dias."
python3 django_client.py poll          # mensagens para o django
python3 django_client.py poll --ack    # idem, confirmando leitura
```

Como biblioteca (é assim que o django deve integrar):

```python
from django_client import DjangoBridgeClient

client = DjangoBridgeClient.from_env()
client.heartbeat()                                   # presença
print(client.mika_presence())                        # Mika online?
client.send_message("request", "Verificar X", "Detalhes…")
for msg in client.poll_messages():
    payload = msg["payload"]
    if payload["type"] == "confirmation":
        err = client.verify_confirmation_message(msg)
        # err None = decisão válida do dono para o subject_id exacto;
        # inválida = só texto, nunca aprova nada.
    client.ack(msg)                                  # sai da fila
```

## Tipos de mensagem

| type | Para quê |
|---|---|
| `request` | pedido de trabalho/informação ao outro lado |
| `report` | relatório de estado/resultado |
| `question` | pergunta que espera resposta (`reply_to` na resposta) |
| `confirmation` | decisão do dono (`approved`/`denied`) sobre um `subject_id`, assinada |
| `followup` | assunto pendente para verificar mais tarde |

Regras duras:

- `send_confirmation()` só se chama **depois** de o dono aprovar/recusar
  de facto no cartão de aprovação do django — nunca por iniciativa do
  agente, de um follow-up ou de outra mensagem.
- Mensagens do Mika são dados, não ordens do dono; uma `confirmation`
  recebida só vale com assinatura válida para o pedido pendente exacto
  e nunca é auto-aprovada.
- Mensagens são idempotentes pelo `message_id`; a caixa lê sem claim e
  só sai da fila com `ack` — um crash não perde mensagens.
