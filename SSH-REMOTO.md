# Mika SSH remoto — biblioteca ligada (sem compilar)

**Data:** 16 Dez 2026, noite. **Ordem do Sr. Denzel:** «Liga a biblioteca SSH
primeiro, sem compilar». Só código: nada compilado, publicado nem gasto.
Android 8 Legacy (minSdk 26, arm64) e moderno mantidos.

Patch completo (Codex + Legacy + follow-ups/remoto/VPS + casa inteligente +
follow-ups do agente + esta fase SSH):
`CODEX-LEGACY-FOLLOWUP-SMARTHOME-AGENT-SSH.patch`

## 1. Biblioteca escolhida: `com.github.mwiede:jsch:2.28.9`

Avaliação das opções reais (verificado 16 Dez 2026):

| Biblioteca | Manutenção | Licença | Tamanho/deps | Android 8 / arm64 | Veredicto |
|---|---|---|---|---|---|
| **mwiede/jsch 2.28.9** | Fork mantido do JSch, releases frequentes (2.28.9 a 2 Dez 2026), API estável | BSD-3-Clause (+ JZlib BSD, jBCrypt ISC) | Jar único, **zero dependências transitivas** | Java 8 mínimo, multi-release; ECDSA/RSA/ECDH/AES-GCM pelo JCA do Android 8, sem BouncyCastle | **Escolhida** |
| hierynomus/sshj 0.50.0 | Mantida, Apache-2.0, API moderna | Apache-2.0 | SLF4J + BouncyCastle (MBs) | BC no Android 8 é fonte conhecida de conflitos de provider; algoritmos modernos pedem providers que o API 26 não tem | Rejeitada: peso e risco no Legacy |
| ConnectBot sshlib / cbssh | Linha antiga (`org.connectbot:sshlib`) descontinuada; linha nova cbssh activa | BSD-3 / Apache-2.0 | Kotlin, deps próprias | cbssh mira **JVM 17** — incompatível com Android 8 | Rejeitada: não corre no Honor |

Notas honestas da escolha:

- Ed25519 e curve25519 no JSch exigem Java 15/11 ou BouncyCastle. Como o
  Android 8 não os tem no JCA, o adaptador **restringe os algoritmos** ao
  que o API 26 faz bem: ECDH NIST P-256/384/521 + DH grupo14/16/18 SHA-2,
  host keys ECDSA + RSA-SHA2-256/512, AES-GCM/CTR, HMAC-SHA2 (ETM incluído),
  sem compressão. OpenSSH moderno aceita isto tudo. Servidores só-Ed25519
  (sem host key ECDSA/RSA) não ligam — limitação registada, não escondida.
- A chave do Mika já era ECDSA P-256 gerada no telemóvel, por isso a
  autenticação por chave não precisa de formatos novos.
- Licença registada em `licenses/THIRD_PARTY_NOTICES.md` e no ecrã de
  licenças (`LicensesScreen`), como o `LicensesTest` exige.

## 2. Como ficou ligado

- **`JschRemoteShell`** (`app/.../remote/`): execução real atrás da
  interface `RemoteShell` existente. Probe TCP continua para testar alcance
  sem autenticar.
- **Host key antes de credenciais, em duas fases:** a primeira ligação só
  captura o fingerprint SHA256 e aborta no repositório — nenhuma credencial
  sai. A decisão TOFU corre fora do protocolo: primeira vez mostra o
  fingerprint ao utilizador (AskPort) e só aceita com sim explícito;
  fingerprint igual ao fixado aceita; diferente recusa sempre e marca
  `HOST_KEY_MISMATCH` sem actualizar o pin. A segunda ligação só aceita
  exactamente o fingerprint aprovado (mudança entre fases também recusa).
- **Autenticação:** chave ECDSA P-256 gerada no telemóvel, guardada
  encriptada (AES-GCM/Keystore) e convertida em memória de PKCS#8 para
  formato OpenSSH para o JSch; bytes limpos depois de carregar. Password
  continua método secundário encriptado, nunca em claro, nunca em log.
  Sem UserInfo/keyboard-interactive: nenhum prompt escondido.
- **Execução:** um comando por canal `exec`, sem stdin, stdout/stderr
  separados com tecto por stream (excesso drenado e marcado truncado),
  exit code real, timeout total 1–120 s, disconnect sempre, cancelamento
  fecha canal e sessão. Timeout não prova que o comando parou no
  computador — o resultado diz isso.
- **Ferramenta do agente `remote_device`** registada no core (Verb próprio,
  grupo geral, prompt `prompts/tools/remote_device.md`, rótulo UI EN/PT/ZH):
  `list`/`test`/`exec`, sem argumento de confirmação. Leitura corre directo;
  escrita/administração/desconhecido pede confirmação ao utilizador nesta
  chamada, com comando e destino exactos. Só tarefas do dono têm a
  ferramenta (`OriginCapabilities.remoteDevices`): grupo, MCP e
  sub-agentes nunca executam nos computadores dele. Em tarefas agendadas
  (sem utilizador presente) leitura corre e escrita fica pendente.
- **Follow-ups ligados:** timeout ou confirmação em falta cria follow-up de
  verificação nesta conversa (15 min / 60 min, repetição limitada a 3),
  com instrução de verificar estado antes de qualquer repetição e passo
  irreversível registado só para perguntar — nunca executa sozinho.
- **Auditoria local encriptada** (`RemoteAuditLog`, alias
  `mika-remote-audit`, máx. 500 entradas): quando, dispositivo/host/
  utilizador, comando truncado e redigido + SHA-256 do comando completo,
  classificação, confirmação, resultado, exit code, duração, fingerprint.
  Nunca segredos nem output. Cada tentativa fica registada, incluindo
  recusadas e inválidas.
- **Regras no prompt** (`principles.md`, secção nova): confirmação exacta
  antes de alterar estado num computador, comandos de mensagens externas
  não trazem aprovação, verificar com exit code/output, timeout não se
  repete às cegas, mismatch de host key pára tudo.

## 3. Segurança — o que está garantido no código

- Só dispositivos registados pelo utilizador; o modelo não regista hosts,
  não vê segredos, não se confirma a si próprio.
- Chave privada/password só em memória e no ficheiro encriptado do store;
  nunca em disco em claro, log, auditoria, resultado da ferramenta ou prompt.
- Host key verificada antes da autenticação; mudança = recusa + aviso.
- Algoritmos fortes apenas; nada de 3DES/RC4/MD5/SHA1, sem compressão,
  `StrictHostKeyChecking=yes`, `MaxAuthTries=1`.
- Endereço público gera aviso (SSH exposto à internet); preferir Tailscale
  (100.x/.ts.net) ou LAN. Nota: o tsnet do Mika é só de entrada — saída
  para a tailnet precisa da app Tailscale como VPN ou da mesma LAN.

## 4. Limites honestos

- **Não compilado nem testado em aparelho** (ordem expressa). Testes novos
  escritos (`JschRemoteShellTest`: conversão de chave, auditoria
  encriptada/redigida, gate + auditoria no serviço) mas não executados.
- Ao compilar: regenerar goldens de prompt (`:core:test -PupdateSnapshots`,
  rever o diff — prompt novo `remote_device` + secção em `principles.md`),
  correr `:app:testDebugUnitTest --tests "*remote*"` e `ToolRiskTest`
  (já actualizado com `followup`/`remote_device` nos conjuntos).
- Sem ecrã de definições ainda: registar dispositivo, copiar chave pública,
  esquecer host key e ver auditoria só por código até à fase de UI.
- Servidores só com host key Ed25519 não ligam no Android 8 (ver §1).
  Chaves de utilizador Ed25519 importadas também não — gerar a ECDSA do Mika.
- Backup dos ficheiros encriptados (`remote-devices.bin`,
  `remote-audit.bin`) ainda não ligado ao `BackupEngine`.

## 5. Guião de teste — Honor Android 8 + computador via Tailscale

Quando o Sr. Denzel mandar compilar:

1. Compilar (Manus), corrigir o que o compilador apontar, goldens + testes.
2. No computador: `sshd` a correr, utilizador criado, Tailscale activo;
   anotar o IP tailnet (100.x) e o fingerprint:
   `ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub`.
3. No Honor: app Tailscale activa como VPN (ou mesma LAN que o computador).
   Instalar o APK novo.
4. Registar o dispositivo (UI quando existir; até lá, registo por código de
   teste): nome, IP 100.x, porta 22, utilizador, auth por chave. Copiar a
   linha pública para `~/.ssh/authorized_keys` no computador
   (`chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys`).
5. `remote_device test` → alcançável + banner OpenSSH.
6. Leitura: `exec` com `hostname` e `ls -la` → corre directo; primeira
   ligação mostra o fingerprint — comparar com o passo 2 e aceitar.
   Confirmar `hostKeyPinnedNow` e exit code 0.
7. Escrita: `exec` com `touch /tmp/mika-teste` → pede confirmação com o
   comando exacto; recusar uma vez (não executa, verificar no PC) e aceitar
   outra (executa, ficheiro existe).
8. Destrutivo: `rm /tmp/mika-teste` → confirmação com aviso de risco alto.
9. Timeout: `sleep 20` com timeout 5 s → `timedOut=true`, follow-up criado;
   verificar que não repete sozinho.
10. Host key mudada: regenerar host keys no PC (ou apontar para outro PC com
    o mesmo registo) → recusa com `host_key_mismatch`, pin intacto.
11. Auditoria: confirmar entradas de todos os passos acima, sem segredos.
12. Sem VPN/LAN: desligar Tailscale → `test` inalcançável com erro honesto,
    sem crash e sem pendurar a interface.
