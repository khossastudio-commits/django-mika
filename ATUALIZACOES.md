# Actualizações dentro do Django Mika (v77)

O app actualiza-se a partir do GitHub do Sr. Denzel, sem Play Store e sem
telemetria. Duas vias independentes:

1. **APK** — GitHub Releases de `khossastudio-commits/django-mika` (fonte
   configurável em Definições → Actualizações; mudar a fonte entra em vigor ao
   reabrir o app).
2. **Skills e prompts** — `update-manifest.json` na branch `main`, com
   SHA-256 por ficheiro. O app descarrega só o que mudou, verifica hash e
   tamanho antes de aplicar, guarda a geração anterior (rollback no ecrã) e
   pede confirmação antes de aplicar. Edições locais do utilizador nunca são
   sobrescritas sem confirmação extra; skills pessoais/importadas nunca são
   tocadas.

## Publicar uma versão nova

1. Subir `versionCode` e pôr `versionName = "2.0.<versionCode>"` em
   `app/build.gradle.kts` (ex.: versionCode 78 → versionName `2.0.78`).
   A tag da release é `v2.0.78` — é assim que o app reconhece a versão nova.
2. Regenerar o manifesto:
   `python3 tools/gerar-manifesto-atualizacoes.py 2.0.78 "O que mudou, em português."`
   Commitar `update-manifest.json` + código na `main` do repo.
   **O manifesto é a listagem completa** de prompts/skills, não só os mudados.
3. Compilar o APK (Manus ou Android Studio), sempre com a **mesma assinatura**
   das versões anteriores — assinatura diferente = o Android recusa instalar
   por cima (teria de desinstalar e perder dados). Builds debug do Manus usam
   a keystore debug dessa máquina; guardar essa keystore é guardar a
   capacidade de actualizar.
4. Criar a release no GitHub com tag `v2.0.78`, notas em português e o APK
   como anexo, nome terminado em `-arm64.apk` (ex.:
   `Django-Mika-2.0.78-arm64.apk`). O GitHub calcula o SHA-256 do anexo e o
   app verifica-o antes de abrir o instalador; para publicar o hash também
   nas notas: `sha256sum Django-Mika-2.0.78-arm64.apk`.
5. No telemóvel: Definições → Actualizações → Verificar agora. Descarregar
   pode ser automático em Wi-Fi (interruptor no ecrã); **instalar pede sempre
   a confirmação do Sr. Denzel** — primeiro no app, depois no instalador do
   sistema. A permissão «Instalar apps e actualizações» está guiada em
   Definições → Activar tudo.

## Só skills/prompts (sem APK novo)

Editar ficheiros em `core/src/main/resources/prompts|skills`, regenerar o
manifesto (passo 2) e commitar na `main`. No telemóvel, Actualizações →
Verificar skills e prompts mostra o changelog e quantos ficheiros mudaram;
aplicar é um toque. Prompts novos entram de imediato; skills novas entram na
sandbox na próxima sincronização dela.

## Limites honestos

- O Android exige sempre a confirmação de instalação fora da Play Store —
  nenhum app se actualiza totalmente sozinho.
- Confiança = HTTPS do GitHub + SHA-256 (APK: também pacote, versão e
  assinatura iguais à instalada). Não há assinatura criptográfica própria do
  manifesto: quem controlar o repo controla as actualizações.
- O corpo `SKILL.md` lido pelo catálogo de guias vem do APK; o overlay de
  skills alimenta os scripts na sandbox. Mudar texto de SKILL.md de forma
  efectiva pede APK novo.
- Um overlay antigo pode sombrear prompts de um APK mais novo até se verificar
  skills/prompts outra vez (o manifesto completo remove o que saiu).
- API do GitHub sem login tem limite de pedidos por hora; verificar muitas
  vezes seguidas pode falhar temporariamente.
