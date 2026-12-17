package com.wangzan101.mika.remote

import com.wangzan101.mika.settings.AesGcmKeyCipher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import javax.crypto.KeyGenerator

class RemoteModuleTest {

    // ---------- CommandClassifier ----------

    @Test
    fun readOnlyAllowlistPasses() {
        listOf(
            "ls -la /home", "cat /etc/hostname", "pwd", "whoami", "df -h", "ps aux",
            "git status", "git -C /srv/app log --oneline -5", "git diff HEAD",
            "git branch --list", "systemctl status nginx", "ip addr show",
            "find /var/log -name '*.log'", "grep -r TODO src", "head -n 20 file.txt",
            "/bin/ls /tmp", "docker ps", "kubectl get pods",
        ).forEach { command ->
            assertEquals(command, CommandClassification.ReadOnly, CommandClassifier.classify(command))
        }
    }

    @Test
    fun writesAndTricksNeedConfirmation() {
        listOf(
            "rm -rf /tmp/x", "echo hi > file.txt", "ls | head", "ls && rm x",
            "cat a; cat b", "echo \$(whoami)", "echo `id`", "sudo ls",
            "apt install curl", "git push", "git -c core.pager=evil log",
            "find . -delete", "tail -f /var/log/syslog", "curl https://example.com",
            "systemctl restart nginx", "env", "LD_PRELOAD=/tmp/x.so ls",
            "comando-inventado --force", "chmod 777 file", "mv a b",
        ).forEach { command ->
            assertTrue(
                command,
                CommandClassifier.classify(command) is CommandClassification.NeedsConfirmation,
            )
        }
        assertTrue(
            (CommandClassifier.classify("rm -rf /") as CommandClassification.NeedsConfirmation).highRisk,
        )
        assertTrue(CommandClassifier.classify("  ") is CommandClassification.Invalid)
    }

    // ---------- Endereços ----------

    @Test
    fun addressClassification() {
        assertEquals(RemoteAddressKind.TAILNET, classifyRemoteAddress("100.87.17.111"))
        assertEquals(RemoteAddressKind.TAILNET, classifyRemoteAddress("calvin.exemplo.ts.net"))
        assertEquals(RemoteAddressKind.PRIVATE_LAN, classifyRemoteAddress("192.168.1.20"))
        assertEquals(RemoteAddressKind.PRIVATE_LAN, classifyRemoteAddress("pc.local"))
        assertEquals(RemoteAddressKind.LOOPBACK, classifyRemoteAddress("127.0.0.1"))
        assertEquals(RemoteAddressKind.PUBLIC, classifyRemoteAddress("203.0.113.10"))
        assertEquals(RemoteAddressKind.PUBLIC, classifyRemoteAddress("vps.example.com"))
        assertNotNull(
            RemoteDevice("1", "vps", "203.0.113.10", 22, "root").publicAddressWarning,
        )
        assertNull(RemoteDevice("1", "pc", "100.87.17.111", 22, "denzel").publicAddressWarning)
    }

    // ---------- Chaves ----------

    @Test
    fun generatedKeyPairHasOpenSshPublicLineAndFingerprint() {
        val pair = RemoteKeyPair.generate("mika@pc-casa")
        assertTrue(pair.publicKeyLine.startsWith("ecdsa-sha2-nistp256 "))
        assertTrue(pair.publicKeyLine.endsWith(" mika@pc-casa"))
        assertTrue(pair.fingerprint.startsWith("SHA256:"))
        // Blob: string("ecdsa-sha2-nistp256") + string("nistp256") + string(ponto 65B)
        val blob = Base64.getDecoder().decode(pair.publicKeyLine.split(' ')[1])
        assertEquals(4 + 19 + 4 + 8 + 4 + 65, blob.size)
        assertEquals(pair.fingerprint, RemoteKeyPair.sha256Fingerprint(blob))
        assertFalse(pair.toString().contains(pair.privateKeyPkcs8Base64))
        assertTrue(pair.privateKeyPem().startsWith("-----BEGIN PRIVATE KEY-----"))
    }

    // ---------- TOFU ----------

    @Test
    fun tofuPolicy() = runBlocking {
        assertEquals(HostKeyDecision.ACCEPT, TofuHostKeyPolicy.decide(null, "SHA256:a"))
        assertEquals(
            HostKeyDecision.REJECT,
            TofuHostKeyPolicy.decide(null, "SHA256:a") { false },
        )
        assertEquals(HostKeyDecision.ACCEPT, TofuHostKeyPolicy.decide("SHA256:a", "SHA256:a"))
        assertEquals(HostKeyDecision.REJECT, TofuHostKeyPolicy.decide("SHA256:a", "SHA256:b"))
    }

    // ---------- Store encriptado ----------

    private fun tempStore(): Pair<RemoteDeviceStore, File> {
        val dir = Files.createTempDirectory("mika-remote-test").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return RemoteDeviceStore(dir, AesGcmKeyCipher { key }) to dir
    }

    @Test
    fun storeRoundTripKeepsSecretEncryptedAndOutOfMetadata() {
        val (store, dir) = tempStore()
        val device = store.add("PC casa", "100.87.17.111", 22, "denzel")
        assertNotNull(device.publicKeyLine)
        assertEquals(listOf(device), store.devices.value)
        assertNotNull(store.secretFor(device.id))

        val onDisk = File(dir, "remote-devices.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(onDisk.contains(store.secretFor(device.id)!!))
        assertFalse(onDisk.contains("100.87.17.111"))

        store.update(device.copy(hostKeyFingerprint = "SHA256:fixado"))
        assertEquals("SHA256:fixado", store.device("PC casa")?.hostKeyFingerprint)
        assertTrue(store.remove(device.id))
        assertTrue(store.devices.value.isEmpty())
    }

    @Test
    fun storeRejectsInvalidAndDuplicate() {
        val (store, _) = tempStore()
        store.add("PC", "100.64.0.2", 22, "denzel")
        assertTrue(runCatching { store.add("pc", "100.64.0.3", 22, "denzel") }.isFailure)
        assertTrue(runCatching { store.add("X", "https://evil.example/x", 22, "denzel") }.isFailure)
        assertTrue(runCatching {
            store.add("Y", "100.64.0.4", 22, "denzel", RemoteAuthMethod.PASSWORD, secret = null)
        }.isFailure)
    }

    @Test
    fun storeEditKeepsKeyAndUnpinsHostKeyOnDestinationChange() {
        val (store, _) = tempStore()
        val device = store.add("PC", "100.64.0.2", 22, "denzel")
        store.update(device.copy(hostKeyFingerprint = "SHA256:fixado",
            lastStatus = RemoteDeviceStatus.CONNECTED))
        val secretBefore = store.secretFor(device.id)

        // Renomear mantém chave e pin.
        val renamed = store.edit(device.id, "PC novo", "100.64.0.2", 22, "denzel",
            RemoteAuthMethod.KEY)
        assertEquals(device.publicKeyLine, renamed.publicKeyLine)
        assertEquals("SHA256:fixado", renamed.hostKeyFingerprint)
        assertEquals(secretBefore, store.secretFor(device.id))

        // Mudar destino desfixa a host key e limpa estado.
        val moved = store.edit(device.id, "PC novo", "100.64.0.9", 2222, "denzel",
            RemoteAuthMethod.KEY)
        assertNull(moved.hostKeyFingerprint)
        assertEquals(RemoteDeviceStatus.UNKNOWN, moved.lastStatus)

        // Nome duplicado de outro dispositivo é recusado.
        store.add("Outro", "100.64.0.3", 22, "denzel")
        assertTrue(runCatching {
            store.edit(device.id, "outro", "100.64.0.9", 2222, "denzel", RemoteAuthMethod.KEY)
        }.isFailure)
    }

    @Test
    fun storeEditAuthTransitionsAndKeyRotation() {
        val (store, _) = tempStore()
        val device = store.add("PC", "100.64.0.2", 22, "denzel")

        // KEY -> PASSWORD sem password é recusado; com password guarda encriptada.
        assertTrue(runCatching {
            store.edit(device.id, "PC", "100.64.0.2", 22, "denzel", RemoteAuthMethod.PASSWORD)
        }.isFailure)
        val withPassword = store.edit(device.id, "PC", "100.64.0.2", 22, "denzel",
            RemoteAuthMethod.PASSWORD, secret = "segredo-teste")
        assertNull(withPassword.publicKeyLine)
        assertEquals("segredo-teste", store.secretFor(device.id))

        // PASSWORD -> KEY sem segredo gera par novo.
        val backToKey = store.edit(device.id, "PC", "100.64.0.2", 22, "denzel",
            RemoteAuthMethod.KEY)
        assertNotNull(backToKey.publicKeyLine)
        assertTrue(store.secretFor(device.id) != "segredo-teste")

        // Rotação gera chave pública diferente.
        val rotated = store.regenerateKey(device.id)
        assertNotNull(rotated.publicKeyLine)
        assertTrue(rotated.publicKeyLine != backToKey.publicKeyLine)
    }

    // ---------- Serviço: confirmação, TOFU, truncagem ----------

    private class FakeShell(
        var fingerprint: String = "SHA256:primeira",
        var stdout: String = "ok",
    ) : RemoteShell {
        var executions = 0
        var lastSecret: String? = null

        override suspend fun probe(device: RemoteDevice, timeoutMs: Long) =
            RemoteProbeResult(reachable = true, sshBanner = "SSH-2.0-OpenSSH_9.6", latencyMs = 3)

        override suspend fun execute(
            device: RemoteDevice, secret: String?, command: String,
            timeoutMs: Long, maxOutputBytes: Int,
            hostKeyDecision: suspend (String) -> HostKeyDecision,
        ): RemoteExecResult {
            if (hostKeyDecision(fingerprint) == HostKeyDecision.REJECT)
                throw RemoteShellException.HostKeyRejected(fingerprint)
            executions++
            lastSecret = secret
            return RemoteExecResult(
                exitCode = 0, stdout = stdout, stderr = "",
                durationMs = 5, hostKeyFingerprint = fingerprint,
            )
        }
    }

    @Test
    fun serviceGatesWritesBehindConfirmation() = runBlocking {
        val (store, _) = tempStore()
        val shell = FakeShell()
        val device = store.add("PC", "100.64.0.2", 22, "denzel")

        // Sem confirmer: escrita não executa.
        val noConfirmer = RemoteDeviceService(store, shell, confirmer = null)
        assertTrue(noConfirmer.execute(device.id, "rm file") is RemoteExecOutcome.ConfirmationRequired)
        assertEquals(0, shell.executions)

        // Leitura executa directo e fixa a host key (TOFU).
        val read = noConfirmer.execute(device.id, "ls -la")
        assertTrue(read is RemoteExecOutcome.Completed)
        assertTrue((read as RemoteExecOutcome.Completed).hostKeyPinnedNow)
        assertEquals("SHA256:primeira", store.device(device.id)?.hostKeyFingerprint)
        assertEquals(store.secretFor(device.id), shell.lastSecret)

        // Recusa do utilizador: não executa.
        val denying = RemoteDeviceService(store, shell, confirmer = RemoteConfirmer { false })
        assertTrue(denying.execute(device.id, "rm file") is RemoteExecOutcome.ConfirmationDenied)
        assertEquals(1, shell.executions)

        // Aprovação: executa.
        val approving = RemoteDeviceService(store, shell, confirmer = RemoteConfirmer { true })
        assertTrue(approving.execute(device.id, "rm file") is RemoteExecOutcome.Completed)
        assertEquals(2, shell.executions)
    }

    @Test
    fun serviceRejectsChangedHostKeyAndTruncatesOutput() = runBlocking {
        val (store, _) = tempStore()
        val shell = FakeShell(stdout = "x".repeat(200_000))
        val device = store.add("PC", "100.64.0.2", 22, "denzel")
        val service = RemoteDeviceService(store, shell, confirmer = RemoteConfirmer { true })

        val first = service.execute(device.id, "cat big", maxOutputBytes = 4096)
        assertTrue(first is RemoteExecOutcome.Completed)
        val result = (first as RemoteExecOutcome.Completed).result
        assertTrue(result.outputTruncated)
        assertTrue(result.stdout.length < 5000)

        shell.fingerprint = "SHA256:outra"
        val second = service.execute(device.id, "ls")
        assertTrue(second is RemoteExecOutcome.Failed)
        assertEquals("host_key_mismatch", (second as RemoteExecOutcome.Failed).kind)
        // Pin antigo intacto.
        assertEquals("SHA256:primeira", store.device(device.id)?.hostKeyFingerprint)
        assertEquals(RemoteDeviceStatus.HOST_KEY_MISMATCH, store.device(device.id)?.lastStatus)
    }

    @Test
    fun toolApiNeverLeaksSecretsAndCannotSelfConfirm() = runBlocking {
        val (store, _) = tempStore()
        val shell = FakeShell()
        val device = store.add("PC", "100.64.0.2", 22, "denzel")
        val api = RemoteDeviceToolApi(RemoteDeviceService(store, shell, confirmer = null))

        val list = api.handle(buildJsonObject { put("action", "list") }).toString()
        assertTrue(list.contains("PC"))
        assertFalse(list.contains(store.secretFor(device.id)!!))
        assertFalse(list.contains(device.publicKeyLine!!))

        // Mesmo com "confirmed":true vindo do modelo, sem confirmer não executa.
        val exec = api.handle(buildJsonObject {
            put("action", "exec"); put("device", "PC"); put("command", "rm -rf /")
            put("confirmed", true)
        }).toString()
        assertTrue(exec.contains("needs_confirmation"))
        assertEquals(0, shell.executions)
    }
}
