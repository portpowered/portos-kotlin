package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.capabilities.Brightness
import com.portoperatingsystem.portos.capabilities.CAPABILITIES
import com.portoperatingsystem.portos.capabilities.Power
import com.portoperatingsystem.portos.models.CapabilityRequestMessage
import com.portoperatingsystem.portos.models.Endpoint
import com.portoperatingsystem.portos.models.Enablement
import com.portoperatingsystem.portos.models.MessageRequestStatus
import com.portoperatingsystem.portos.models.PowerPowerAttributeValue
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

class ModelsTest {
    @Test
    fun unknownEnumValuesRoundTrip() {
        val text = endpointJson("e1").replace("\"ENABLED\"", "\"HIBERNATING\"")
        val ep = PortosJson.decodeFromString(serializer<Endpoint>(), text)
        assertEquals(Enablement("HIBERNATING"), ep.enablement)
        assertFalse(ep.enablement.isKnown)
        assertTrue(Enablement.ENABLED.isKnown)
        val back = PortosJson.encodeToJsonElement(serializer<Endpoint>(), ep).jsonObject
        assertEquals("HIBERNATING", back["enablement"].stringOrNull())
        assertTrue(MessageRequestStatus("SOMETHING_NEW").isFinal(), "unknown statuses are final")
        assertFalse(MessageRequestStatus.QUEUED.isFinal())
    }

    @Test
    fun unknownFieldsAreIgnoredAndAbsentOptionalsStayOut() {
        val ep = PortosJson.decodeFromString(serializer<Endpoint>(), endpointJson("e1", extra = ""","futureField":{"x":1}"""))
        assertEquals("e1", ep.id)
        val back = PortosJson.encodeToJsonElement(serializer<Endpoint>(), ep).jsonObject
        assertFalse("attributes" in back, "absent optional fields are not written as null")
    }

    @Test
    fun capabilityMessagesUseTheEnvelope() {
        val msg = Power.turnOff()
        assertEquals(
            """{"header":{"namespace":"${Power.NAMESPACE}","name":"turn-off","version":"${Power.VERSION}"},"body":{}}""",
            msg.toJson().toString(),
        )
        val raw = CapabilityRequestMessage(msg.toJson())
        val decoded = PortosJson.decodeFromString(serializer<CapabilityRequestMessage>(), PortosJson.encodeToString(serializer<CapabilityRequestMessage>(), raw))
        assertEquals(raw, decoded, "raw unions keep unknown variants as JSON")
        assertEquals(Power, CAPABILITIES["power@1.0"])
        assertTrue(Brightness.messages.any { it.name == "set-brightness" })
    }

    @Test
    fun attributesReadTyped() {
        val attrs = ""","attributes":[{"namespace":"${Power.NAMESPACE}","name":"power","value":{"value":"ON"},"autoUpdateFrequency":"REALTIME","retrievability":"RETRIEVABLE"}]"""
        val ep = PortosJson.decodeFromString(serializer<Endpoint>(), endpointJson("e1", extra = attrs))
        val power = Power.Attributes.power.read(ep.attributes)
        assertNotNull(power)
        assertEquals(PowerPowerAttributeValue.ON, power.value)
    }

    @Test
    fun sdkVersionMatchesGradleProperties() {
        val props = Properties().apply { File("gradle.properties").inputStream().use { load(it) } }
        assertEquals(props.getProperty("VERSION_NAME"), SDK_VERSION)
    }

    @Test
    fun emptyObjectsEncodeAsEmptyJson() {
        assertEquals(JsonObject(emptyMap()), Power.turnOn().toJson()["body"])
    }
}
