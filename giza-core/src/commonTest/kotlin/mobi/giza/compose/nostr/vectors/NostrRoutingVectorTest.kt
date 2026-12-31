package mobi.giza.compose.nostr.vectors

import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.NostrRoutingV1
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * MDK's byte fixtures for `marmot.transport.nostr.routing.v1` (`0x8004`): the component that
 * names a current-profile room's kind:445 address and relays, which this app files as a
 * `MarmotRouting` row. A decoder that read these differently would put a White Noise group's
 * traffic at the wrong `h` tag, or apply a relay list the group never agreed to.
 */
class NostrRoutingVectorTest {
    @Test
    fun `MDK's two-relay state decodes, and re-encodes to the same bytes`() {
        val root = MarmotVectorFixtures.ROUTING_VALID_STATE.root()
        val bytes = root.obj("bytes")
        val expected = root.obj("expected")
        assertTrue(expected.bool("valid"))

        val routing = NostrRoutingV1.decode(bytes.string("hex").hexToByteArray())

        assertEquals(expected.obj("fields").string("nostr_group_id_hex"), routing.nostrGroupIdHex)
        assertEquals(expected.obj("fields").strings("relays"), routing.relays)
        assertEquals(bytes.string("hex"), routing.encode().toHexKey())
    }

    @Test
    fun `the state sits in the dictionary as MDK writes the entry`() {
        val root = MarmotVectorFixtures.ROUTING_VALID_STATE.root()
        val bytes = root.obj("bytes")

        assertEquals(root.obj("component").string("id"), AppComponentIds.toHex(NostrRoutingV1.COMPONENT_ID))
        val entry = ComponentData(NostrRoutingV1.COMPONENT_ID, bytes.string("hex").hexToByteArray())
        assertEquals(bytes.string("component_data_hex"), entry.toTlsBytes().toHexKey())
    }

    @Test
    fun `MDK's full-replacement update decodes with the state codec`() {
        val root = MarmotVectorFixtures.ROUTING_VALID_UPDATE.root()
        val hex = root.obj("bytes").string("hex")
        val expected = root.obj("expected")
        assertTrue(expected.bool("valid"))

        val routing = NostrRoutingV1.decode(hex.hexToByteArray())

        assertEquals(expected.obj("fields").string("nostr_group_id_hex"), routing.nostrGroupIdHex)
        assertEquals(expected.obj("fields").strings("relays"), routing.relays)
        assertEquals(hex, routing.encode().toHexKey())
    }

    @Test
    fun `an update naming one relay twice is refused, as MDK refuses it`() {
        val root = MarmotVectorFixtures.ROUTING_DUPLICATE_RELAY.root()
        val expected = root.obj("expected")
        assertFalse(expected.bool("valid"))
        assertEquals(listOf("duplicate_relay"), expected.strings("errors"))

        val refusal = assertFailsWith<IllegalArgumentException> {
            NostrRoutingV1.decode(root.obj("bytes").string("hex").hexToByteArray())
        }
        assertTrue(refusal.message.orEmpty().contains("duplicate"), "refused, but not for the duplicate: ${refusal.message}")
    }
}
