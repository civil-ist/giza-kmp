package mobi.giza.compose.nostr.vectors

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.mls.tree.Lifetime
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import mobi.giza.compose.managers.GIZA_ORDINARY_SUPPORTED_COMPONENTS

/**
 * A KeyPackage MDK made, and the tags MDK published it under, as marmot-ts recorded them.
 *
 * The two fixtures are one publication: the `i` tag of the second is the KeyPackageRef of the
 * first, which [the ref is the i tag MDK published it under] checks rather than assumes. Read
 * together they are the bytes a White Noise user's kind:30443 carries, and what this app has to
 * accept before it can invite that user to anything.
 *
 * The app checks a KeyPackage with marmot-kmp's validators before storing it (`NostrDao`), and
 * builds its own with marmot-kmp's factory (`DatabaseMarmotRepository`), so those are what run
 * here: the code paths, not a copy of them.
 */
class KeyPackageVectorTest {
    private val lifetimeRoot = MarmotVectorFixtures.KEY_PACKAGE_LIFETIME.root()
    private val tagsRoot = MarmotVectorFixtures.KEY_PACKAGE_TAGS.root()
    private val safeAadRoot = MarmotVectorFixtures.SAFE_AAD.root()

    private val keyPackageBytes = lifetimeRoot.obj("lifetime").string("key_package_tls_hex").hexToByteArray()
    private val keyPackage = KeyPackageUtils.decodeKeyPackage(keyPackageBytes)
    private val validationTime = lifetimeRoot.long("validation_time")

    private val mdkTags: List<List<String>> =
        tagsRoot.getValue("tags").jsonArray.map { tag -> tag.jsonArray.map { it.jsonPrimitive.content } }

    private fun mdkTag(name: String): List<String> = mdkTags.single { it.first() == name }

    @Test
    fun `MDK's framed KeyPackage decodes and its signature verifies`() {
        assertEquals(lifetimeRoot.obj("lifetime").string("key_package_tls_sha256"), sha256(keyPackageBytes).toHexKey())

        assertEquals(1, keyPackage.cipherSuite)
        assertIs<Credential.Basic>(keyPackage.leafNode.credential)
        assertTrue(keyPackage.verifySignature(), "MDK's KeyPackage signature does not verify")
    }

    @Test
    fun `the ref is the i tag MDK published it under`() {
        assertEquals(mdkTag("i")[1], keyPackage.reference().toHexKey())
        assertEquals(mdkTag("mls_ciphersuite")[1], AppComponentIds.toHex(keyPackage.cipherSuite))
    }

    @Test
    fun `its lifetime is the one MDK recorded, and the app accepts it at MDK's validation time`() {
        val recorded = lifetimeRoot.obj("lifetime")
        val lifetime = assertNotNull(keyPackage.leafNode.lifetime)

        assertEquals(recorded.long("not_before"), lifetime.notBefore)
        assertEquals(recorded.long("not_after"), lifetime.notAfter)
        assertEquals(recorded.string("serialized_hex"), lifetime.toTlsBytes().toHexKey())
        assertTrue(KeyPackageUtils.hasValidLifetime(keyPackage, validationTime))
    }

    @Test
    fun `the app draws the lifetime boundaries where MDK draws them`() {
        val boundaries = lifetimeRoot.obj("boundaries")

        boundaries.keys.forEach { name ->
            val case = boundaries.obj(name)
            val lifetime = Lifetime(case.long("not_before"), case.long("not_after"))
            val candidate = keyPackage.copy(leafNode = keyPackage.leafNode.copy(lifetime = lifetime))

            assertEquals(case.bool("current"), validationTime in lifetime.notBefore..lifetime.notAfter, "$name: current")
            assertEquals(
                case.bool("range_acceptable"),
                lifetime.notAfter - lifetime.notBefore <= KeyPackageUtils.MAX_LIFETIME_SECONDS,
                "$name: range",
            )
            assertEquals(case.bool("accepted"), KeyPackageUtils.hasValidLifetime(candidate, validationTime), "$name: accepted")
        }
    }

    @Test
    fun `its leaf advertises what MDK recorded`() {
        val recorded = lifetimeRoot.obj("capabilities")
        val dictionary = assertNotNull(AppDataDictionary.fromExtensions(keyPackage.leafNode.extensions))

        assertEquals(recorded.ints("advertised_extensions"), keyPackage.leafNode.capabilities.extensions)
        assertEquals(recorded.ints("advertised_proposals"), keyPackage.leafNode.capabilities.proposals)
        assertEquals(
            recorded.ints("advertised_app_components"),
            ComponentsList.decode(assertNotNull(dictionary[ComponentsList.APP_COMPONENTS_ID])),
        )
    }

    @Test
    fun `its account identity proof verifies against its own credential`() {
        val identity = assertIs<Credential.Basic>(keyPackage.leafNode.credential).identity

        assertTrue(KeyPackageUtils.hasValidAccountIdentityProof(keyPackage, identity))
    }

    @Test
    fun `the app reads every field of MDK's tags`() {
        val event = KeyPackageEvent(
            id = "0".repeat(64),
            pubKey = "a1".repeat(32),
            createdAt = validationTime,
            tags = mdkTags.map { it.toTypedArray() }.toTypedArray(),
            content = "",
            sig = "0".repeat(128),
        )

        assertEquals(tagsRoot.long("kind"), KeyPackageEvent.KIND.toLong())
        assertEquals(mdkTag("d")[1], event.dTag())
        assertEquals(mdkTag("mls_protocol_version")[1], event.mlsProtocolVersion())
        assertEquals(mdkTag("i")[1], event.keyPackageRef())
        assertEquals(mdkTag("mls_ciphersuite")[1], event.mlsCiphersuite())
        assertEquals(mdkTag("mls_extensions").drop(1), event.mlsExtensions())
        assertEquals(mdkTag("mls_proposals").drop(1), event.mlsProposals())
        assertEquals(mdkTag("app_components").drop(1), event.appComponents())
    }

    @Test
    fun `the app publishes the tags MDK publishes, in MDK's id-list form`() = runTest {
        val bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = NostrSignerInternal(KeyPair()),
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val template = KeyPackageEvent.buildCurrentProfileFrom(
            keyPackage = bundle.keyPackage,
            dTagSlot = KeyPackageUtils.generateRandomDTag(),
            clientName = "vectors",
        )
        val ours = template.tags.map { it.toList() }

        // The same tag names, each exactly once: MDK's set, plus the optional `client` tag.
        assertEquals(mdkTags.map { it.first() }.toSet() + "client", ours.map { it.first() }.toSet())
        ours.groupBy { it.first() }.forEach { (name, tags) -> assertEquals(1, tags.size, "$name appears ${tags.size} times") }

        // Each id list in MDK's form: one tag, lowercase 0x-prefixed four-digit hex, no repeats.
        val idForm = Regex("0x[0-9a-f]{4}")
        listOf("mls_ciphersuite", "mls_extensions", "mls_proposals", "app_components").forEach { name ->
            mdkTag(name).drop(1).forEach { assertTrue(idForm.matches(it), "MDK's $name has '$it'") }
            val values = ours.single { it.first() == name }.drop(1)
            assertTrue(values.isNotEmpty(), "our $name is empty")
            values.forEach { assertTrue(idForm.matches(it), "our $name has '$it'") }
            assertEquals(values.distinct(), values, "our $name repeats a value")
        }

        // MDK's leaf advertises app_data_dictionary and app_data_update, and so does ours.
        val recorded = lifetimeRoot.obj("capabilities")
        assertTrue(bundle.keyPackage.leafNode.capabilities.extensions.containsAll(recorded.ints("advertised_extensions")))
        assertTrue(bundle.keyPackage.leafNode.capabilities.proposals.containsAll(recorded.ints("advertised_proposals")))
    }

    @Test
    fun `MDK's leaf safe_aad entry is the bytes the app's leaf carries`() = runTest {
        val bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = NostrSignerInternal(KeyPair()),
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val ours = assertNotNull(AppDataDictionary.fromExtensions(bundle.keyPackage.leafNode.extensions))
        val safeAad = assertNotNull(ours[ComponentsList.SAFE_AAD_ID], "the app's KeyPackage leaf carries no safe_aad entry")

        assertEquals(safeAadRoot.string("safe_aad_hex"), safeAad.toHexKey())

        // The fixture projects MDK's leaf dictionary down to its safe_aad entry alone.
        val projection = AppDataDictionary(listOf(ComponentData(ComponentsList.SAFE_AAD_ID, safeAad))).toBytes()
        assertEquals(safeAadRoot.string("dictionary_hex"), projection.toHexKey())
        assertEquals(safeAadRoot.string("dictionary_sha256"), sha256(projection).toHexKey())

        // MDK advertises the app_components component itself (0x0001) beside the Marmot ids,
        // as draft-ietf-mls-extensions requires of anything supporting app_data_dictionary.
        assertTrue(ComponentsList.APP_COMPONENTS_ID in safeAadRoot.ints("advertised_app_components"))
        val advertised = ComponentsList.decode(assertNotNull(ours[ComponentsList.APP_COMPONENTS_ID]))
        assertTrue(AppComponentIds.ACCOUNT_IDENTITY_PROOF_V2 in advertised, "the app's leaf does not advertise 0x8009")
    }
}
