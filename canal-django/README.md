# Canal django ↔ Mika (v72)

A VM do django não aceita ligações de entrada, por isso o **Mika escuta** e o
**django liga-se ao telemóvel** pela tailnet (aparelho «mika»).

## No telemóvel
1. Instalar a v72 por cima da anterior, abrir o Mika.
2. Definições → Computadores e casa → secção **Canal django**: confirmar
   «A escutar na porta 8769» e copiar o token.
3. Entregar o token ao django por canal seguro (chat principal).

## No django
```bash
mkdir -p ~/.config/django-mika
printf '%s' '<token>' > ~/.config/django-mika/token && chmod 600 ~/.config/django-mika/token
python3 ~/workspace/projects/mika/canal-django/cliente.py ping
python3 ~/workspace/projects/mika/canal-django/cliente.py estado
python3 ~/workspace/projects/mika/canal-django/cliente.py mensagem "Olá, Sr. Denzel"
python3 ~/workspace/projects/mika/canal-django/cliente.py tarefa "…"   # fica pendente
python3 ~/workspace/projects/mika/canal-django/cliente.py respostas --desde 0
```

## Segurança
- Sem `Authorization: Bearer <token>` válido: **401**, sem detalhes.
- Token de 48 caracteres, guardado encriptado (AES/GCM, chave no Keystore).
- Regenerar no telemóvel invalida o anterior na hora.
- **Tarefas nunca executam sozinhas**: ficam pendentes para confirmação do
  Sr. Denzel no telemóvel. Mensagens só notificam e ficam registadas.
- O servidor escuta em todas as interfaces (tailnet + LAN); o token é a
  barreira. Não partilhar o token fora do django.

## Limites Android 8 / EMUI
- Sem foreground service novo: se o sistema matar o processo em segundo
  plano, o canal cai até o Mika ser aberto outra vez.
- Bateria: manter o Mika fora da optimização de bateria da EMUI ajuda.
