package mobi.giza.compose.hermes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HermesValidationJvmTest {
    private val validHex = "a".repeat(64)
    private val validNpub = "npub1flac02t5hw6jljk8x7mec22uq37ert8d3y3mpwzcma726g5pz4lsmfzlk6"

    @Test
    fun slugValidationRejectsReservedAndInvalidNames() {
        assertTrue(HermesValidation.isValidSlug("civilist-ops"))
        assertTrue(HermesValidation.isValidSlug("a1"))
        assertFalse(HermesValidation.isValidSlug("default"))
        assertFalse(HermesValidation.isValidSlug("main"))
        assertFalse(HermesValidation.isValidSlug("UpperCase"))
        assertFalse(HermesValidation.isValidSlug("-leading-hyphen"))
        assertFalse(HermesValidation.isValidSlug("bad/slug"))
    }

    @Test
    fun publicKeyValidationAcceptsHexAndValidNpub() {
        assertEquals(validHex, HermesValidation.normalizePublicKey(validHex.uppercase()))
        assertEquals(validNpub, HermesValidation.normalizePublicKey(validNpub))
        assertNull(HermesValidation.normalizePublicKey("npub1invalidchecksum"))
        assertNull(HermesValidation.normalizePublicKey("1234"))
    }

    @Test
    fun endpointValidationEnforcesHttpsUnlessLoopbackOptIn() {
        assertEquals("https://agents.civil.ist", HermesValidation.normalizeEndpointUrl("https://agents.civil.ist/"))
        assertEquals("https://agents.civil.ist:8443", HermesValidation.normalizeEndpointUrl("https://agents.civil.ist:8443"))
        assertNull(HermesValidation.normalizeEndpointUrl("http://agents.civil.ist"))
        assertNull(HermesValidation.normalizeEndpointUrl("https://agents.civil.ist/v1/rpc"))
        assertNull(HermesValidation.normalizeEndpointUrl("https://user:pass@agents.civil.ist"))
        assertNull(HermesValidation.normalizeEndpointUrl("http://127.0.0.1:8473", allowLoopbackHttp = false))
        assertEquals("http://127.0.0.1:8473", HermesValidation.normalizeEndpointUrl("http://127.0.0.1:8473", allowLoopbackHttp = true))
    }

    @Test
    fun relayOriginValidationAcceptsOnlyWssSchemesMatchingBridge() {
        assertEquals("wss://relay.twentyone.ist", HermesValidation.normalizeRelayOrigin("wss://relay.twentyone.ist/"))
        assertEquals("wss://relay.twentyone.ist:8443", HermesValidation.normalizeRelayOrigin("WSS://Relay.TwentyOne.ist:8443"))
        assertEquals("wss://relay.twentyone.ist", HermesValidation.normalizeRelayOrigin("wss://relay.twentyone.ist:443"))
        assertNull(HermesValidation.normalizeRelayOrigin("https://relay.twentyone.ist"))
        assertNull(HermesValidation.normalizeRelayOrigin("http://relay.twentyone.ist"))
        assertNull(HermesValidation.normalizeRelayOrigin("ws://relay.twentyone.ist"))
        assertNull(HermesValidation.normalizeRelayOrigin("wss://relay.twentyone.ist/path"))
        assertNull(HermesValidation.normalizeRelayOrigin("wss://user:pass@relay.twentyone.ist"))

        val httpsDraft = HermesValidation.validateCreateDraft(
            name = "civilist-ops",
            relaysInput = "https://relay.twentyone.ist",
            allowedUsersInput = validHex,
            allowedGroupsInput = "",
            requireMention = true,
            modelPreset = "opencode-go",
            modelId = "deepseek-v4.1-flash",
            apiKey = "",
            requiresApiKey = false,
        )
        assertNull(httpsDraft.spec)
        assertNotNull(httpsDraft.errors.relays)
    }

    @Test
    fun createDraftValidationDeduplicatesAndEnforcesApiKeyRules() {
        val valid = HermesValidation.validateCreateDraft(
            name = "civilist-ops",
            relaysInput = "wss://ephemeral.mantra.press, wss://nos.lol\nwss://ephemeral.mantra.press",
            allowedUsersInput = "$validHex, $validNpub, $validHex",
            allowedGroupsInput = "B".repeat(64),
            requireMention = true,
            modelPreset = "opencode-go",
            modelId = "deepseek-v4.1-flash",
            apiKey = "",
            requiresApiKey = false,
        )
        assertFalse(valid.errors.hasErrors)
        assertNotNull(valid.spec)
        assertEquals(listOf("wss://ephemeral.mantra.press", "wss://nos.lol"), valid.spec.relays)
        assertEquals(listOf(validHex, validNpub), valid.spec.allowedUsers)
        assertEquals(listOf("b".repeat(64)), valid.spec.allowedGroups)

        val missingKey = HermesValidation.validateCreateDraft(
            name = "civilist-ops",
            relaysInput = "wss://ephemeral.mantra.press",
            allowedUsersInput = validHex,
            allowedGroupsInput = "",
            requireMention = true,
            modelPreset = "kimi-code-k3.1-pro",
            modelId = "k3.1-pro",
            apiKey = "",
            requiresApiKey = true,
        )
        assertNull(missingKey.spec)
        assertNotNull(missingKey.errors.apiKey)

        val badKey = HermesValidation.validateApiKey("sk-bad\nnewline")
        assertNotNull(badKey)
    }
}
