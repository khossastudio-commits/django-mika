package com.wangzan101.mika.remote

import com.wangzan101.mika.settings.AesGcmKeyCipher
import kotlinx.coroutines.runBlocking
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

/**
 * Testes da fase SSH real, sem rede: conversão da chave gerada para formato
 * OpenSSH, auditoria encriptada/redigida e registo no serviço. A ligação a
 * um sshd real é teste manual no Honor (ver SSH-REMOTO.md).
 */
class JschRemoteShellTest {

    @Test
    fun generatedKeyConvertsToOpenSshPrivateFormat() {
        val pair = RemoteKeyPair.generate("mika@pc")
        val device = RemoteDevice(
            id = "1", name = "PC", host = "100.64.0.2", port = 22,
            username = "denzel", publicKeyLine = pair.publicKeyLine,
        )
        val bytes = JschRemoteShell.privateKeyBytes(device, pair.privateKeyPkcs8Base64)
        assertNotNull(bytes)
        val pem = bytes!!.toString(Charsets.US_ASCII)
        assertTrue(pem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(pem.trimEnd().endsWith("-----END OPENSSH PRIVATE KEY-----"))

        val body = Base64.getDecoder().decode(
            pem.lineSequence().filter { !it.startsWith("-----") }.joinToString(""),
        )
        assertTrue(body.toString(Charsets.US_ASCII).startsWith("openssh-key-v1"))
        // A chave pública embutida tem de ser a mesma da linha authorized_keys.
        val publicBlob = Base64.getDecoder().decode(pair.publicKeyLine.split(' ')[1])
        assertTrue(containsSubarray(body, publicBlob))
        assertEquals(
            pair.fingerprint,
            RemoteKeyPair.sha256Fingerprint(JschRemoteShell.publicKeyBytes(device)!!),
        )
    }

    @Test
    fun importedPemPassesThroughAndMissingSecretIsNull() {
        val device = RemoteDevice("1", "PC", "100.64.0.2", 22, "denzel")
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n"
        assertEquals(pem, JschRemoteShell.privateKeyBytes(device, pem)?.toString(Charsets.US_ASCII))
        assertNull(JschRemoteShell.privateKeyBytes(device, null))
        assertNull(JschRemoteShell.privateKeyBytes(device, "  "))
        assertNull(JschRemoteShell.privateKeyBytes(device, "não-é-base64!!"))
    }

    @Test
    fun auditPreviewRedactsSecrets() {
        val preview = RemoteAuditLog.commandPreview(
            "curl -H 'Authorization: Bearer abc123' https://user:pass@example.com/x?token=segredo password=hunter2",
        )
        assertFalse(preview.contains("abc123"))
        assertFalse(preview.contains("user:pass"))
        assertFalse(preview.contains("segredo"))
        assertFalse(preview.contains("hunter2"))
        assertTrue(preview.length <= 240)
        assertEquals(64, RemoteAuditLog.commandHash("ls").length)
    }

    @Test
    fun auditLogIsEncryptedAndRoundTrips() {
        val dir = Files.createTempDirectory("mika-remote-audit").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val log = RemoteAuditLog(dir, AesGcmKeyCipher { key })
        log.record(
            RemoteAuditEntry(
                atMs = 1_700_000_000_000,
                deviceId = "1", deviceName = "PC casa", host = "100.64.0.2",
                username = "denzel",
                commandPreview = RemoteAuditLog.commandPreview("ls -la /home/denzel"),
                commandSha256 = RemoteAuditLog.commandHash("ls -la /home/denzel"),
                classification = "read_only", highRisk = false,
                confirmation = "not_needed", outcome = "completed",
                exitCode = 0, durationMs = 42,
                hostKeyFingerprint = "SHA256:abc",
            ),
        )
        val onDisk = File(dir, "remote-audit.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(onDisk.contains("100.64.0.2"))
        assertFalse(onDisk.contains("ls -la"))
        val entries = log.entries()
        assertEquals(1, entries.size)
        assertEquals("completed", entries[0].outcome)
        assertEquals(0, entries[0].exitCode)
    }

    @Test
    fun serviceAuditsDeniedAndCompletedExecutions() = runBlocking {
        val dir = Files.createTempDirectory("mika-remote-audit-service").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = RemoteDeviceStore(dir, AesGcmKeyCipher { key })
        val audit = RemoteAuditLog(dir, AesGcmKeyCipher { key })
        val device = store.add("PC", "100.64.0.2", 22, "denzel")
        val shell = object : RemoteShell {
            override suspend fun probe(device: RemoteDevice, timeoutMs: Long) =
                RemoteProbeResult(reachable = true, sshBanner = "SSH-2.0-OpenSSH_9.6")

            override suspend fun execute(
                device: RemoteDevice, secret: String?, command: String,
                timeoutMs: Long, maxOutputBytes: Int,
                hostKeyDecision: suspend (String) -> HostKeyDecision,
            ): RemoteExecResult {
                assertEquals(HostKeyDecision.ACCEPT, hostKeyDecision("SHA256:primeira"))
                return RemoteExecResult(0, "ok", "", durationMs = 3, hostKeyFingerprint = "SHA256:primeira")
            }
        }
        val service = RemoteDeviceService(
            store, shell, confirmer = RemoteConfirmer { false }, audit = audit,
        )
        assertTrue(service.execute(device.id, "rm file") is RemoteExecOutcome.ConfirmationDenied)
        assertTrue(service.execute(device.id, "ls") is RemoteExecOutcome.Completed)

        val entries = audit.entries()
        assertEquals(2, entries.size)
        assertEquals("confirmation_denied", entries[0].outcome)
        assertEquals("denied", entries[0].confirmation)
        assertEquals("completed", entries[1].outcome)
        assertEquals("read_only", entries[1].classification)
        assertEquals("SHA256:primeira", entries[1].hostKeyFingerprint)
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        for (i in 0..haystack.size - needle.size) {
            if (needle.indices.all { haystack[i + it] == needle[it] }) return true
        }
        return false
    }
}
