package com.wangzan101.mika.smarthome.providers

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SmartHomeProvidersTest {

    // ---------- confirmação (regra dura) ----------

    private class FakeProvider : BaseSmartHomeProvider() {
        override val providerId = "fake"
        override val displayName = "Fake"
        override val kind = SmartProviderKind.HTTP_GENERIC
        var executions = 0
        val device = SmartHomeDevice("dev1", providerId, "Luz", SmartHomeDeviceKind.LIGHT)

        override suspend fun listDevices() = listOf(device)
        override suspend fun readState(deviceId: String) = SmartHomeState(deviceId, on = false)
        override suspend fun execute(
            deviceId: String,
            action: SmartHomeAction,
            confirmation: UserConfirmation?,
        ): SmartHomeOutcome {
            confirmationGate(device, action, confirmation)?.let { return it }
            executions++
            return SmartHomeOutcome.Completed()
        }
    }

    @Test
    fun executeWithoutConfirmationIsRefused() = runBlocking {
        val provider = FakeProvider()
        val outcome = provider.execute("dev1", SmartHomeAction.TurnOn, null)
        assertTrue(outcome is SmartHomeOutcome.ConfirmationRequired)
        assertEquals(0, provider.executions)
    }

    @Test
    fun confirmationIsBoundToDeviceActionAndSingleUse() = runBlocking {
        val provider = FakeProvider()
        // Token de outra acção não serve.
        val wrongAction = UserConfirmation.grantedByUser("fake", "dev1", SmartHomeAction.TurnOff)
        assertTrue(
            provider.execute("dev1", SmartHomeAction.TurnOn, wrongAction)
                is SmartHomeOutcome.ConfirmationRequired,
        )
        // Token expirado não serve.
        val expired = UserConfirmation.grantedByUser(
            "fake", "dev1", SmartHomeAction.TurnOn,
            nowMs = System.currentTimeMillis() - 10_000, ttlMs = 1_000,
        )
        assertTrue(
            provider.execute("dev1", SmartHomeAction.TurnOn, expired)
                is SmartHomeOutcome.ConfirmationRequired,
        )
        assertEquals(0, provider.executions)
        // Token válido executa uma vez; replay é recusado.
        val token = UserConfirmation.grantedByUser("fake", "dev1", SmartHomeAction.TurnOn)
        assertTrue(provider.execute("dev1", SmartHomeAction.TurnOn, token) is SmartHomeOutcome.Completed)
        assertTrue(
            provider.execute("dev1", SmartHomeAction.TurnOn, token)
                is SmartHomeOutcome.ConfirmationRequired,
        )
        assertEquals(1, provider.executions)
    }

    @Test
    fun executeConfirmedAsksFirst() = runBlocking {
        val provider = FakeProvider()
        assertTrue(
            provider.executeConfirmed(provider.device, SmartHomeAction.Unlock, null)
                is SmartHomeOutcome.ConfirmationRequired,
        )
        assertTrue(
            provider.executeConfirmed(provider.device, SmartHomeAction.TurnOn) { false }
                is SmartHomeOutcome.ConfirmationDenied,
        )
        assertEquals(0, provider.executions)
        var askedHighRisk = false
        val outcome = provider.executeConfirmed(provider.device, SmartHomeAction.Unlock) { request ->
            askedHighRisk = request.highRisk
            true
        }
        assertTrue(outcome is SmartHomeOutcome.Completed)
        assertTrue("destrancar tem de ser assinalado highRisk", askedHighRisk)
        assertEquals(1, provider.executions)
    }

    @Test
    fun wakeOnLanRefusesWithoutConfirmationBeforeNetwork() = runBlocking {
        val provider = WakeOnLanProvider(
            devices = listOf(WolDeviceConfig("pc", "PC", "AA:BB:CC:DD:EE:FF")),
        )
        assertTrue(
            provider.execute("pc", SmartHomeAction.Wake, null)
                is SmartHomeOutcome.ConfirmationRequired,
        )
        // Estado WoL é sempre desconhecido, nunca inventado.
        assertNull(provider.readState("pc").on)
    }

    // ---------- Home Assistant: parsing ----------

    private val haStatesJson = """
        [
          {"entity_id":"light.sala","state":"on","attributes":{
             "friendly_name":"Luz da sala","brightness":128,
             "rgb_color":[255,128,0],"color_temp_kelvin":3000,
             "supported_color_modes":["rgb","color_temp"]}},
          {"entity_id":"switch.tomada","state":"off","attributes":{"friendly_name":"Tomada"}},
          {"entity_id":"climate.quarto","state":"heat","attributes":{
             "friendly_name":"AC quarto","current_temperature":24.5,"temperature":22.0}},
          {"entity_id":"lock.porta","state":"locked","attributes":{"friendly_name":"Porta"}},
          {"entity_id":"cover.estores","state":"open","attributes":{
             "friendly_name":"Estores","current_position":70}},
          {"entity_id":"media_player.tv","state":"playing","attributes":{
             "friendly_name":"TV","volume_level":0.4,"media_title":"Jornal",
             "supported_features":12345}},
          {"entity_id":"sensor.temp","state":"21.5","attributes":{
             "friendly_name":"Temperatura","unit_of_measurement":"°C","device_class":"temperature"}},
          {"entity_id":"binary_sensor.movimento","state":"on","attributes":{"friendly_name":"Movimento"}},
          {"entity_id":"light.quebrada","state":"unavailable","attributes":{"friendly_name":"Quebrada"}},
          {"entity_id":"person.denzel","state":"home","attributes":{"friendly_name":"Denzel"}}
        ]
    """.trimIndent()

    @Test
    fun homeAssistantParsesStatesAndIgnoresUnsupportedDomains() {
        val parsed = HomeAssistantMapping.parseStates(haStatesJson, "ha-casa")
        // person.* fora; os outros 9 entram.
        assertEquals(9, parsed.size)
        val byId = parsed.associateBy { it.first.id }

        val (light, lightState) = byId.getValue("light.sala")
        assertEquals("Luz da sala", light.name)
        assertEquals(SmartHomeDeviceKind.LIGHT, light.kind)
        assertTrue(SmartHomeCapability.BRIGHTNESS in light.capabilities)
        assertTrue(SmartHomeCapability.COLOR_RGB in light.capabilities)
        assertTrue(SmartHomeCapability.COLOR_TEMPERATURE in light.capabilities)
        assertEquals(true, lightState.on)
        assertEquals(50, lightState.brightnessPercent)
        assertEquals(RgbColor(255, 128, 0), lightState.color)
        assertEquals(3000, lightState.colorTemperatureKelvin)

        val climateState = byId.getValue("climate.quarto").second
        assertEquals(true, climateState.on)
        assertEquals("heat", climateState.mode)
        assertEquals(24.5, climateState.currentTemperatureCelsius!!, 0.001)
        assertEquals(22.0, climateState.targetTemperatureCelsius!!, 0.001)

        assertEquals(true, byId.getValue("lock.porta").second.locked)
        assertEquals(70, byId.getValue("cover.estores").second.coverPositionPercent)

        val tvState = byId.getValue("media_player.tv").second
        assertEquals("playing", tvState.mode)
        assertEquals(40, tvState.volumePercent)
        assertEquals("Jornal", tvState.detail)

        val sensorState = byId.getValue("sensor.temp").second
        assertEquals("21.5", sensorState.sensorValue)
        assertEquals("°C", sensorState.sensorUnit)
        assertNull(sensorState.on)

        assertEquals(true, byId.getValue("binary_sensor.movimento").second.on)

        val broken = byId.getValue("light.quebrada")
        assertFalse(broken.first.available)
        assertNull(broken.second.on)
    }

    @Test
    fun homeAssistantServiceCalls() {
        val brightness = HomeAssistantMapping.serviceCall(
            "light.sala", SmartHomeAction.SetBrightness(60),
        )!!
        assertEquals("light", brightness.domain)
        assertEquals("turn_on", brightness.service)
        assertEquals(60, brightness.data["brightness_pct"]?.jsonPrimitive?.intOrNull)
        assertEquals("light.sala", brightness.data["entity_id"]?.jsonPrimitive?.content)

        val color = HomeAssistantMapping.serviceCall(
            "light.sala", SmartHomeAction.SetColor(RgbColor(1, 2, 3)),
        )!!
        assertEquals(
            listOf(1, 2, 3),
            color.data["rgb_color"]!!.jsonArray.map { (it as JsonPrimitive).intOrNull },
        )

        assertEquals(
            "unlock",
            HomeAssistantMapping.serviceCall("lock.porta", SmartHomeAction.Unlock)!!.service,
        )
        assertEquals(
            "set_temperature",
            HomeAssistantMapping.serviceCall(
                "climate.quarto", SmartHomeAction.SetTargetTemperature(21.0),
            )!!.service,
        )
        val volume = HomeAssistantMapping.serviceCall(
            "media_player.tv", SmartHomeAction.SetVolume(40),
        )!!
        assertEquals("volume_set", volume.service)
        assertEquals(0.4, volume.data["volume_level"]!!.jsonPrimitive.content.toDouble(), 0.001)

        // Não suportados: null honesto, sem inventar serviço.
        assertNull(HomeAssistantMapping.serviceCall("sensor.temp", SmartHomeAction.TurnOn))
        assertNull(HomeAssistantMapping.serviceCall("media_player.tv", SmartHomeAction.Toggle))
        assertNull(HomeAssistantMapping.serviceCall("climate.quarto", SmartHomeAction.Toggle))
        assertNull(HomeAssistantMapping.serviceCall("light.sala", SmartHomeAction.Unlock))
        assertNull(HomeAssistantMapping.serviceCall("light.sala", SmartHomeAction.Wake))
    }

    @Test
    fun homeAssistantUrlRules() {
        assertNull(HomeAssistantUrls.validate("https://ha.exemplo.com"))
        assertNull(HomeAssistantUrls.validate("http://192.168.1.10:8123"))
        assertNull(HomeAssistantUrls.validate("http://homeassistant.local:8123"))
        assertNull(HomeAssistantUrls.validate("http://100.87.17.111:8123"))
        assertNotNull(HomeAssistantUrls.validate("http://203.0.113.10:8123"))
        assertNotNull(HomeAssistantUrls.validate("ftp://192.168.1.10"))
        assertEquals(1, HomeAssistantUrls.warnings("http://192.168.1.10:8123").size)
        assertTrue(HomeAssistantUrls.warnings("https://ha.exemplo.com").isEmpty())
    }

    // ---------- MQTT: fio ----------

    @Test
    fun mqttConnectPacket() {
        val packet = MqttWire.encodeConnect(
            clientId = "mika", username = "user", password = "pass", keepAliveSeconds = 60,
        )
        assertEquals(0x10, packet[0].toInt() and 0xFF)
        val body = packet.copyOfRange(2, packet.size)
        // variable header: "MQTT", nível 4, flags clean+user+pass, keepalive 60
        assertEquals(0, body[0].toInt())
        assertEquals(4, body[1].toInt())
        assertEquals("MQTT", String(body, 2, 4, Charsets.UTF_8))
        assertEquals(4, body[6].toInt())
        assertEquals(0xC2, body[7].toInt() and 0xFF)
        assertEquals(60, body[9].toInt())
        val text = String(packet, Charsets.UTF_8)
        assertTrue(text.contains("mika") && text.contains("user") && text.contains("pass"))
    }

    @Test
    fun mqttRemainingLengthVarint() {
        assertEquals(listOf(0), MqttWire.encodeRemainingLength(0).map { it.toInt() and 0xFF })
        assertEquals(listOf(127), MqttWire.encodeRemainingLength(127).map { it.toInt() and 0xFF })
        assertEquals(
            listOf(0x80, 0x01),
            MqttWire.encodeRemainingLength(128).map { it.toInt() and 0xFF },
        )
        assertEquals(
            listOf(0xC1, 0x02),
            MqttWire.encodeRemainingLength(321).map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun mqttPublishSubscribeRoundTrip() {
        val publish = MqttWire.encodePublish(
            "casa/luz/set", "ON".toByteArray(), qos = 1, packetId = 42, retain = true,
        )
        val decoded = MqttWire.readPacket(ByteArrayInputStream(publish)) as MqttPacket.Publish
        assertEquals("casa/luz/set", decoded.topic)
        assertEquals("ON", decoded.payload.toString(Charsets.UTF_8))
        assertEquals(1, decoded.qos)
        assertEquals(42, decoded.packetId)
        assertTrue(decoded.retain)

        val subscribe = MqttWire.encodeSubscribe(7, listOf("casa/luz" to 1))
        assertEquals(0x82, subscribe[0].toInt() and 0xFF)

        val connAck = MqttWire.readPacket(ByteArrayInputStream(byteArrayOf(0x20, 0x02, 0x00, 0x00)))
        assertEquals(MqttPacket.ConnAck(false, 0), connAck)
        val pubAck = MqttWire.readPacket(ByteArrayInputStream(byteArrayOf(0x40, 0x02, 0x00, 0x2A)))
        assertEquals(MqttPacket.PubAck(42), pubAck)
        val subAck = MqttWire.readPacket(
            ByteArrayInputStream(byteArrayOf(0x90.toByte(), 0x03, 0x00, 0x07, 0x01)),
        )
        assertEquals(MqttPacket.SubAck(7, listOf(1)), subAck)
    }

    @Test
    fun mqttRejectsWildcardPublishTopic() {
        try {
            MqttWire.encodePublish("casa/+/set", ByteArray(0))
            fail("wildcard em tópico de publicação devia ser recusado")
        } catch (expected: IllegalArgumentException) {
            // esperado
        }
    }

    @Test
    fun mqttPayloadParsingAndCommands() {
        val lamp = MqttDeviceConfig(
            id = "lamp", name = "Lâmpada", kind = SmartHomeDeviceKind.LIGHT,
            commandTopic = "zigbee2mqtt/lamp/set", stateTopic = "zigbee2mqtt/lamp",
            onPayload = "{\"state\":\"ON\"}", offPayload = "{\"state\":\"OFF\"}",
            brightnessPayloadTemplate = "{\"brightness\":{value}}", brightnessMax = 254,
        )
        val state = MqttPayloads.parseState(
            lamp,
            "{\"state\":\"ON\",\"brightness\":254,\"color\":{\"r\":10,\"g\":20,\"b\":30},\"color_temp\":370}",
        )
        assertEquals(true, state.on)
        assertEquals(100, state.brightnessPercent)
        assertEquals(RgbColor(10, 20, 30), state.color)
        assertEquals(2702, state.colorTemperatureKelvin)

        val (topic, payload) = MqttPayloads.commandFor(lamp, SmartHomeAction.SetBrightness(50))!!
        assertEquals("zigbee2mqtt/lamp/set", topic)
        assertEquals("{\"brightness\":127}", payload)

        val plug = MqttDeviceConfig(
            id = "plug", name = "Tomada",
            commandTopic = "cmnd/tomada/POWER", stateTopic = "stat/tomada/POWER",
        )
        assertEquals(true, MqttPayloads.parseState(plug, "ON").on)
        assertEquals(false, MqttPayloads.parseState(plug, "OFF").on)
        assertNull(MqttPayloads.parseState(plug, "???").on)
        assertNull(MqttPayloads.commandFor(plug, SmartHomeAction.SetColor(RgbColor(1, 2, 3))))
    }

    @Test
    fun mqttBrokerWarnings() {
        assertTrue(
            MqttBrokerConfig(id = "a", host = "203.0.113.10").warnings().isNotEmpty(),
        )
        assertTrue(
            MqttBrokerConfig(id = "a", host = "192.168.1.10", password = "x")
                .warnings().isNotEmpty(),
        )
        assertTrue(
            MqttBrokerConfig(id = "a", host = "192.168.1.10").warnings().isEmpty(),
        )
        assertTrue(
            MqttBrokerConfig(id = "a", host = "broker.exemplo.com", port = 8883, useTls = true)
                .warnings().isEmpty(),
        )
    }

    // ---------- HTTP genérico ----------

    @Test
    fun httpTemplatesAndStatusParsing() {
        assertEquals(
            "http://x/dimmer/60",
            HttpTemplates.render("http://x/dimmer/{value}", percent = 60),
        )
        val tasmotaRule = HttpStatusRule(jsonKey = "POWER", jsonOnValue = "ON")
        assertEquals(true, HttpTemplates.parseOnOff("{\"POWER\":\"ON\"}", tasmotaRule))
        assertEquals(false, HttpTemplates.parseOnOff("{\"POWER\":\"OFF\"}", tasmotaRule))
        val shellyRule = HttpStatusRule(jsonKey = "ison", jsonOnValue = "true")
        assertEquals(true, HttpTemplates.parseOnOff("{\"ison\":true}", shellyRule))
        assertEquals(false, HttpTemplates.parseOnOff("{\"ison\":false}", shellyRule))
        val containsRule = HttpStatusRule(onContains = "state=on", offContains = "state=off")
        assertEquals(false, HttpTemplates.parseOnOff("state=off", containsRule))
        assertNull(HttpTemplates.parseOnOff("???", containsRule))
        assertNull(HttpTemplates.validateUrl("http://192.168.1.50/cm"))
        assertNotNull(HttpTemplates.validateUrl("192.168.1.50/cm"))
        assertTrue(HttpTemplates.isPublicHttp("http://203.0.113.10/on"))
        assertFalse(HttpTemplates.isPublicHttp("http://192.168.1.50/on"))
    }

    @Test
    fun httpPresets() {
        val tasmota = HttpPresets.tasmota("t1", "Tomada", "192.168.1.50", relay = 1)
        assertEquals("http://192.168.1.50/cm?cmnd=Power1%20On", tasmota.on!!.url)
        assertEquals("POWER1", tasmota.statusRule.jsonKey)

        val shellyLight = HttpPresets.shellyGen1(
            "s1", "Luz", "shelly.local", kind = SmartHomeDeviceKind.LIGHT,
        )
        assertEquals("http://shelly.local/light/0?turn=on", shellyLight.on!!.url)
        assertTrue(shellyLight.brightness!!.url.contains("brightness={value}"))

        val shelly2 = HttpPresets.shellyGen2("s2", "Tomada", "192.168.1.51")
        assertEquals("output", shelly2.statusRule.jsonKey)
        assertTrue(shelly2.on!!.url.contains("Switch.Set"))

        val esp = HttpPresets.espHomeSwitch("e1", "Relé", "esp.local", "rele_sala")
        assertEquals("POST", esp.on!!.method)
        assertEquals("http://esp.local/switch/rele_sala/turn_on", esp.on!!.url)
    }

    // ---------- Wake-on-LAN ----------

    @Test
    fun magicPacketBytes() {
        val mac = WakeOnLan.parseMac("AA:BB:CC:DD:EE:FF")!!
        val packet = WakeOnLan.magicPacket(mac)
        assertEquals(102, packet.size)
        assertTrue(packet.copyOfRange(0, 6).all { it == 0xFF.toByte() })
        for (repeat in 0 until 16) {
            assertTrue(
                packet.copyOfRange(6 + repeat * 6, 12 + repeat * 6).contentEquals(mac),
            )
        }
        assertEquals(108, WakeOnLan.magicPacket(mac, "010203040506").size)
    }

    @Test
    fun macParsingValidation() {
        assertNotNull(WakeOnLan.parseMac("aa-bb-cc-dd-ee-ff"))
        assertNotNull(WakeOnLan.parseMac("AABBCCDDEEFF"))
        assertNull(WakeOnLan.parseMac("AA:BB:CC:DD:EE"))
        assertNull(WakeOnLan.parseMac("ZZ:BB:CC:DD:EE:FF"))
        assertNull(WakeOnLan.parseMac("FF:FF:FF:FF:FF:FF"))
        assertNull(WakeOnLan.parseMac("00:00:00:00:00:00"))
        assertNull(WakeOnLan.parseMac("01:00:5E:00:00:01")) // multicast
    }
}
