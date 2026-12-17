# Dispositivos remotos (SSH / Tailscale) — módulo `remote/`

Ligar o Mika a outros computadores do utilizador (PC na tailnet, servidor na
LAN, VPS) para testar ligação e executar comandos, com confirmação do
utilizador para tudo o que altera estado. Relatório completo da fase SSH:
`SSH-REMOTO.md` na raiz do projecto.

## O que funciona neste pacote

| Ficheiro | O quê |
|---|---|
| `RemoteDevice.kt` | Modelo (nome, endereço, porta SSH, utilizador, auth, estado/última ligação, fingerprint fixado), validação, classificação do endereço (tailnet 100.64/10 + `.ts.net`, LAN, loopback, **público → aviso**). |
| `RemoteDeviceStore.kt` | Registo persistente: ficheiro único em `filesDir/remote/remote-devices.bin`, **todo encriptado AES-GCM com chave AndroidKeyStore** (alias `mika-remote-devices`). Escrita atómica. Metadados expostos sem segredos; segredo só via `secretFor()` interno. |
| `RemoteKeyPair.kt` | Par ECDSA P-256 gerado no telemóvel (API 26+, sem libs extra). Linha `authorized_keys` + fingerprint SHA256 OpenSSH. Privada só em memória e no ficheiro encriptado. |
| `CommandClassifier.kt` | Allowlist de leitura (`ls`, `cat`, `df`, `ps`, `git status/log/diff`, `systemctl status`, …). Pipes/redirecionamentos/substituições/compostos/`sudo`/desconhecidos ⇒ confirmação. Destrutivos marcados `highRisk`. Puro/testável. |
| `RemoteShell.kt` | Interface de transporte + política **TOFU** de host key + probe TCP real (alcançável? banner SSH? sem enviar segredo). |
| `JschRemoteShell.kt` | **Execução SSH real** via `com.github.mwiede:jsch:2.28.9`. Host key capturada e aprovada **antes** de qualquer credencial (duas fases); algoritmos restringidos ao que o Android 8 faz sem BouncyCastle (ECDH NIST/DH grupo14+, host keys ECDSA/RSA-SHA2, AES-GCM/CTR, HMAC-SHA2; sem Ed25519/curve25519 nem algoritmos fracos); chave gerada convertida em memória para formato OpenSSH; timeout, output com tecto por stream, disconnect sempre. |
| `RemoteAuditLog.kt` | Auditoria local encriptada (alias `mika-remote-audit`, máx. 500 entradas): o quê/onde/quando, classificação, confirmação, resultado, exit code, fingerprint. Comando truncado/redigido + SHA-256; nunca segredos nem output. |
| `RemoteDeviceService.kt` | Regras num só sítio: leitura directa, escrita só com confirmação do utilizador (sem confirmer ⇒ não executa), timeout 1–120 s, output truncado (def. 64 KiB), TOFU fixa/avisa e recusa mudança de host key sem actualizar o pin, estado/última ligação actualizados, auditoria de cada tentativa. |
| `RemoteDeviceTool.kt` | API JSON `remote_device` (list/test/exec) para UI/testes, sem argumento de confirmação. A ferramenta do agente vive no core (`RemoteDeviceTool` + porta `RemoteDevicePort` + adaptador `LocalRemoteDevicePort`), confirmação via AskPort, só em tarefas do dono, com follow-up automático quando um trabalho remoto fica pendente (timeout/confirmação em falta). |

Testes: `RemoteModuleTest.kt` + `JschRemoteShellTest.kt` (conversão de chave,
auditoria encriptada/redigida, gate de confirmação). **Não compilado nesta
entrega** (ordem expressa) — correr `:app:testDebugUnitTest` na integração e
o guião manual do `SSH-REMOTO.md` contra um sshd real.

## Biblioteca SSH: mwiede/jsch

Escolhida por ser Java 8, jar único sem dependências transitivas, mantida
(2.28.9, Dez 2026) e compatível com Android 8/arm64 sem BouncyCastle — ao
contrário de sshj (SLF4J + BouncyCastle, conflitos de provider no Android 8)
e do ConnectBot sshlib/cbssh (JVM 17 na linha nova; linha antiga
descontinuada). Licença BSD-3-Clause (+ JZlib BSD, jBCrypt ISC), registada
em `licenses/THIRD_PARTY_NOTICES.md` e no ecrã de licenças. Detalhe e
comparação em `SSH-REMOTO.md`.

Cliente `ssh` do sandbox Linux continua rejeitado: meter a chave privada no
sandbox expô-la-ia a qualquer script do agente.

## Tailscale: atenção ao que já existe

O Tailscale que o Mika já traz (`companions/tailscale`, tsnet) é **só de
entrada**: junta-se à tailnet e expõe o Mika via Funnel. **Não** dá saída
para ligar a outros nós da tailnet. Um endereço `100.x`/`.ts.net` registado
aqui só é alcançável se a app oficial Tailscale estiver activa como VPN no
telemóvel, ou o destino estiver na mesma LAN / acessível por outra via.
Evolução natural: dial de saída no companion Go (tsnet `Dial`) como proxy
SOCKS5 local. Até lá, o probe diz honestamente se o destino é alcançável.

Permissão `INTERNET` já existe no manifest; nada a acrescentar.

## O que falta para funcionar de verdade no telemóvel

1. Compilar (quando o Sr. Denzel disser), regenerar goldens de prompt,
   correr os testes novos e corrigir o que o compilador apontar.
2. Ecrã de definições para registar dispositivos, mostrar/copiar a chave
   pública, testar ligação, esquecer host key e ver a auditoria (sem UI, o
   registo só é acessível por código).
3. Teste real Honor Android 8 + computador via Tailscale (guião em
   `SSH-REMOTO.md`): sshd a correr, chave pública em `authorized_keys`
   (700/600), app Tailscale como VPN ou mesma LAN.
4. Backup: incluir `remote-devices.bin`/`remote-audit.bin` + aliases no
   `BackupEngine` como os outros segredos (senão, desinstalar perde as
   chaves geradas — comportamento actual, documentado no store).
