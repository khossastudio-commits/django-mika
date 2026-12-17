# Boas-vindas do Django Mika 2.0

Pedido do Sr. Denzel (2026-12-16 21:31 CAT): no início do chat, o app apresenta-se.

## Frase final

- **Português:** «Olá, sou o Django Mika. Peça-me para fazer algo — continuo as tarefas agendadas e os follow-ups mesmo com você offline, no telemóvel e, quando ligados, nos seus computadores e na VPS.»
- **Inglês:** "Hi, I'm Django Mika. Ask me to do something — I keep scheduled tasks and follow-ups going even while you're offline, on this phone and, when connected, on your computers and VPS."

A frase não promete o que não faz: o trabalho offline são tarefas agendadas/follow-ups no telemóvel e, quando ligados, dispositivos remotos/VPS.

## Como ficou

- Aparece só no estado vazio de uma conversa nova (`ChatEmptyState.kt`, testTag `empty-welcome`), por baixo da saudação por hora do dia e da pergunta «O que o Django Mika deve fazer?» (nome actualizado em PT/EN).
- Some com a primeira mensagem — nunca se repete dentro da conversa.
- Por baixo continuam os 3 exemplos rápidos existentes (chips tocáveis que preenchem o campo de texto).
- Estilo visual existente: texto centrado, largura máxima 340dp, cor secundária do tema. Sem APIs novas — Android 8 intacto.
- Textos em `strings_chat.xml` (EN) e `values-pt/strings_chat.xml` (PT), chave `chat_welcome_intro`; outras línguas caem para o inglês até serem traduzidas.

## Compilação

A compilação no Manus já estava a correr com o patch anterior (`DJANGO-MIKA-2-CONECTORES.patch`) e **não foi tocada**. Esta alteração vai no patch novo completo `DJANGO-MIKA-2-BOASVINDAS.patch`, para a compilação seguinte. Só código, nada compilado aqui.
