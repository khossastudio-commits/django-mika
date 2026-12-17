package com.wangzan101.mika.smarthome

import com.wangzan101.mika.settings.AesGcmKeyCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

class SmartHomeDiscoveryTest {

    // ---------- Classificação por serviço mDNS ----------

    @Test
    fun mdnsClassificationByService() {
        assertEquals(
            SmartDeviceType.PRINTER,
            DeviceClassifier.classifyMdns("_ipp._tcp", "HP LaserJet").type,
        )
        assertEquals(
            SmartDeviceType.SPEAKER,
            DeviceClassifier.classifyMdns("_spotify-connect._tcp", "Coluna sala").type,
        )
        assertEquals(
            SmartDeviceType.COMPUTER,
            DeviceClassifier.classifyMdns("_ssh._tcp", "pc-casa").type,
        )
        assertTrue(
            SmartCapability.WAKE in DeviceClassifier.classifyMdns("_ssh._tcp", "pc-casa").capabilities,
        )
        // Cast: modelo no TXT decide TV vs coluna.
        assertEquals(
            SmartDeviceType.TV,
            DeviceClassifier.classifyMdns(
                "_googlecast._tcp", "TV sala", mapOf("md" to "Chromecast"),
            ).type,
        )
        assertEquals(
            SmartDeviceType.SPEAKER,
            DeviceClassifier.classifyMdns(
                "_googlecast._tcp", "Cozinha", mapOf("md" to "Google Home Mini"),
            ).type,
        )
        // _http sem pistas: UNKNOWN honesto, só estado.
        val unknown = DeviceClassifier.classifyMdns("_http._tcp", "device-1234")
        assertEquals(SmartDeviceType.UNKNOWN, unknown.type)
        assertEquals(setOf(SmartCapability.STATE), unknown.capabilities)
    }

    @Test
    fun homeKitCategoryFromTxt() {
        // ci=5 Lighting, ci=6 Door Lock, ci=9 Thermostat (HAP spec).
        assertEquals(
            SmartDeviceType.LIGHT,
            DeviceClassifier.classifyMdns("_hap._tcp", "Luz", mapOf("ci" to "5")).type,
        )
        val lock = DeviceClassifier.classifyMdns("_hap._tcp", "Porta", mapOf("ci" to "6"))
        assertEquals(SmartDeviceType.LOCK, lock.type)
        assertTrue(SmartCapability.LOCK in lock.capabilities)
        assertEquals(
            SmartDeviceType.THERMOSTAT,
            DeviceClassifier.classifyMdns("_hap._tcp", "AC", mapOf("ci" to "9")).type,
        )
    }

    @Test
    fun bleClassificationByServiceUuid() {
        val sensor = DeviceClassifier.classifyBle(
            listOf("0000181a-0000-1000-8000-00805f9b34fb"), null,
        )
        assertEquals(SmartDeviceType.SENSOR, sensor.type)
        assertEquals("181a", DeviceClassifier.shortUuid("0000181A-0000-1000-8000-00805F9B34FB"))
        // UUID proprietário sem nome: UNKNOWN, não adivinhar.
        assertEquals(
            SmartDeviceType.UNKNOWN,
            DeviceClassifier.classifyBle(listOf("12345678-1234-1234-1234-123456789abc"), null).type,
        )
    }

    // ---------- Id estável / MAC ----------

    @Test
    fun stableIdPrefersMacThenProviderThenMdns() {
        assertEquals(
            "mac:aa:bb:cc:dd:ee:ff",
            stableSmartDeviceId(
                SmartDeviceSource.MANUAL,
                SmartDeviceAddress(host = "192.168.1.50", macAddress = "aa-bb-cc-dd-ee-ff"),
                "PC",
            ),
        )
        assertEquals(
            "home_assistant:light.sala",
            stableSmartDeviceId(
                SmartDeviceSource.HOME_ASSISTANT,
                SmartDeviceAddress(providerRef = "light.sala"),
                "Luz da sala",
            ),
        )
        assertEquals(
            "mdns:_googlecast._tcp/sala-de-estar",
            stableSmartDeviceId(
                SmartDeviceSource.MDNS,
                SmartDeviceAddress(serviceType = "_googlecast._tcp", serviceName = "Sala de estar"),
                "Sala de estar",
            ),
        )
        assertEquals("AA:BB:CC:DD:EE:FF", normalizeMacAddress("aabb.ccdd.eeff"))
        assertNull(normalizeMacAddress("AA:BB:CC"))
        assertNull(normalizeMacAddress("não é mac"))
    }

    // ---------- Deduplicação ----------

    private fun castDevice(lastSeen: Long) = SmartDevice(
        id = "mdns:_googlecast._tcp/sala",
        name = "Sala",
        type = SmartDeviceType.SPEAKER,
        source = SmartDeviceSource.MDNS,
        address = SmartDeviceAddress(
            host = "192.168.1.60", port = 8009,
            serviceType = "_googlecast._tcp", serviceName = "Sala",
        ),
        capabilities = setOf(SmartCapability.MEDIA, SmartCapability.STATE),
        lastSeenMs = lastSeen,
    )

    @Test
    fun sameHostAndNameMergesAcrossServices() {
        val spotify = SmartDevice(
            id = "mdns:_spotify-connect._tcp/sala",
            name = "Sala",
            type = SmartDeviceType.SPEAKER,
            source = SmartDeviceSource.MDNS,
            address = SmartDeviceAddress(
                host = "192.168.1.60", port = 4070,
                serviceType = "_spotify-connect._tcp", serviceName = "Sala",
            ),
            capabilities = setOf(SmartCapability.MEDIA),
            lastSeenMs = 2_000,
        )
        val merged = DeviceDeduplication.deduplicate(listOf(castDevice(1_000), spotify))
        assertEquals(1, merged.size)
        assertEquals(2_000L, merged.single().lastSeenMs)
    }

    @Test
    fun savedRenameAndFavouriteWinOverRediscovery() {
        val saved = castDevice(1_000).copy(
            id = "mac:aa:bb:cc:dd:ee:ff",
            name = "Coluna da sala",
            discoveredName = "Sala",
            saved = true,
            favourite = true,
            address = castDevice(1_000).address.copy(macAddress = "AA:BB:CC:DD:EE:FF"),
        )
        val rediscovered = castDevice(5_000).copy(
            address = castDevice(5_000).address.copy(macAddress = "AA:BB:CC:DD:EE:FF"),
            state = SmartDeviceState(mediaPlaying = true),
        )
        val merged = DeviceDeduplication.deduplicate(listOf(saved, rediscovered)).single()
        assertEquals("Coluna da sala", merged.name)
        assertEquals("Sala", merged.discoveredName)
        assertTrue(merged.saved && merged.favourite)
        assertEquals(true, merged.state.mediaPlaying)
        assertEquals(5_000L, merged.lastSeenMs)
    }

    @Test
    fun differentDevicesOnDifferentHostsDoNotMerge() {
        val other = castDevice(1_000).copy(
            id = "mdns:_googlecast._tcp/cozinha",
            name = "Cozinha",
            address = SmartDeviceAddress(
                host = "192.168.1.61", port = 8009,
                serviceType = "_googlecast._tcp", serviceName = "Cozinha",
            ),
        )
        assertEquals(2, DeviceDeduplication.deduplicate(listOf(castDevice(1_000), other)).size)
    }

    // ---------- Manual + Wake-on-LAN ----------

    @Test
    fun manualValidation() {
        assertTrue(validateManualDevice("PC", "192.168.1.50", null, "AA:BB:CC:DD:EE:FF").isEmpty())
        assertTrue(validateManualDevice("PC", null, null, "AA:BB:CC:DD:EE:FF").isEmpty()) // só WoL
        assertTrue(validateManualDevice("", "192.168.1.50", null, null).isNotEmpty())
        assertTrue(validateManualDevice("PC", "http://192.168.1.50", null, null).isNotEmpty())
        assertTrue(validateManualDevice("PC", null, null, null).isNotEmpty())
        assertTrue(validateManualDevice("PC", null, null, "xyz").isNotEmpty())
        assertTrue(validateManualDevice("PC", "192.168.1.50", 70_000, null).isNotEmpty())
    }

    @Test
    fun wakeOnLanMagicPacket() {
        val packet = WakeOnLan.magicPacket("AA:BB:CC:DD:EE:FF")
        assertNotNull(packet)
        assertEquals(102, packet!!.size)
        assertTrue(packet.take(6).all { it == 0xFF.toByte() })
        // MAC repetido 16 vezes a seguir ao cabeçalho.
        assertEquals(0xAA.toByte(), packet[6])
        assertEquals(0xFF.toByte(), packet[101])
        assertNull(WakeOnLan.magicPacket("inválido"))
    }

    // ---------- Permissões por versão ----------

    @Test
    fun blePermissionsBySdk() {
        // Android 8 (API 26) e 11 (API 30): localização fina.
        assertEquals(
            listOf("android.permission.ACCESS_FINE_LOCATION"),
            SmartHomePermissions.bleScanRuntimePermissions(26),
        )
        assertEquals(
            listOf("android.permission.ACCESS_FINE_LOCATION"),
            SmartHomePermissions.bleScanRuntimePermissions(30),
        )
        // Android 12+ (API 31+): BLUETOOTH_SCAN, sem localização.
        assertEquals(
            listOf("android.permission.BLUETOOTH_SCAN"),
            SmartHomePermissions.bleScanRuntimePermissions(31),
        )
        assertEquals(
            listOf("android.permission.BLUETOOTH_SCAN"),
            SmartHomePermissions.bleScanRuntimePermissions(35),
        )
        assertTrue(SmartHomePermissions.mdnsRuntimePermissions(26).isEmpty())
    }

    // ---------- Risco/confirmação ----------

    @Test
    fun commandRiskRules() {
        val lock = SmartDevice(
            id = "x", name = "Porta", type = SmartDeviceType.LOCK,
            source = SmartDeviceSource.HOME_ASSISTANT,
        )
        val light = lock.copy(type = SmartDeviceType.LIGHT, name = "Luz")
        val camera = lock.copy(type = SmartDeviceType.CAMERA, name = "Câmara")
        assertEquals(
            SmartCommandRisk.NEEDS_CONFIRMATION,
            smartCommandRisk(lock, SmartCommand.SetLocked(false)),
        )
        assertEquals(
            SmartCommandRisk.REVERSIBLE,
            smartCommandRisk(lock, SmartCommand.SetLocked(true)),
        )
        assertEquals(
            SmartCommandRisk.NEEDS_CONFIRMATION,
            smartCommandRisk(camera, SmartCommand.SetPower(false)),
        )
        assertEquals(
            SmartCommandRisk.REVERSIBLE,
            smartCommandRisk(light, SmartCommand.SetPower(false)),
        )
        assertEquals(
            SmartCommandRisk.READ_ONLY,
            smartCommandRisk(light, SmartCommand.QueryState),
        )
        assertEquals(
            SmartCommandRisk.NEEDS_CONFIRMATION,
            smartCommandRisk(light, SmartCommand.Wake),
        )
    }

    // ---------- Store encriptado + registo ----------

    private fun tempRegistry(): Triple<SmartDeviceRegistry, File, javax.crypto.SecretKey> {
        val dir = Files.createTempDirectory("mika-smarthome-test").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = SmartDeviceStore(dir, AesGcmKeyCipher { key })
        return Triple(SmartDeviceRegistry(store), dir, key)
    }

    @Test
    fun savedDevicesPersistEncryptedAndEphemeralDoNot() {
        val (registry, dir, key) = tempRegistry()
        val manual = registry.addManual(
            name = "PC do escritório",
            host = "192.168.1.50",
            macAddress = "AA:BB:CC:DD:EE:FF",
            type = SmartDeviceType.COMPUTER,
            favourite = true,
        )
        assertTrue(manual.saved)
        assertTrue(manual.isWakeable)
        assertEquals("mac:aa:bb:cc:dd:ee:ff", manual.id)

        registry.ingestDiscovery(listOf(castDevice(1_000)))
        assertEquals(2, registry.devices.value.size)

        // Em disco: encriptado, sem nome/IP/MAC em claro; efémero não está lá.
        val onDisk = File(dir, "saved-devices.bin").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(onDisk.contains("PC do escrit"))
        assertFalse(onDisk.contains("192.168.1.50"))
        assertFalse(onDisk.contains("AA:BB:CC:DD:EE:FF"))

        // Novo registo sobre o mesmo ficheiro/chave: guardado volta, efémero não.
        val reloaded = SmartDeviceRegistry(SmartDeviceStore(dir, AesGcmKeyCipher { key }))
        assertEquals(listOf(manual.id), reloaded.devices.value.map { it.id })
        assertEquals(manual.id, registry.find("PC do escritório")?.id)
        registry.clearDiscovered()
        assertEquals(listOf(manual.id), registry.devices.value.map { it.id })
    }

    @Test
    fun renameEphemeralSavesIt() {
        val (registry, _, _) = tempRegistry()
        registry.ingestDiscovery(listOf(castDevice(1_000)))
        val renamed = registry.rename("mdns:_googlecast._tcp/sala", "Coluna da sala")
        assertNotNull(renamed)
        assertEquals("Coluna da sala", renamed!!.name)
        assertTrue(renamed.saved)
        // Redescoberta com o nome antigo não desfaz o renome.
        registry.ingestDiscovery(listOf(castDevice(2_000)))
        assertEquals("Coluna da sala", registry.find(renamed.id)?.name)
        assertEquals(1, registry.devices.value.size)
    }
}
