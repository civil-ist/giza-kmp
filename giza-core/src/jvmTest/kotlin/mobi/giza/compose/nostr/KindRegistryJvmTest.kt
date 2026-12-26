package mobi.giza.compose.nostr

import mobi.giza.compose.SourceTree
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * That every custom kind the library declares sits in a band [KindRegistry] reserves, so that a host
 * choosing kinds outside the bands cannot collide with one (docs/kind-registry.md).
 *
 * Read from the source rather than from a list of objects, so that a kind added in a new file is
 * checked without anybody remembering to add it here.
 */
class KindRegistryJvmTest {

    /** NIP-defined kinds the library uses with their standard meaning, inside the custom ranges. */
    private val standard = setOf(
        30443,  // Marmot KeyPackage
        30617, 30618,  // NIP-34 repository announcement and state
    )

    private val declared: Map<Int, List<String>> by lazy {
        // A constant typed Kind, or named for one: `val PROPOSAL: Kind = 30320`, `const val KIND = 30329`.
        // Not every 4-5 digit constant -- a 30-second timeout is 30000 too.
        val constant = Regex("""\b(?:const\s+)?val\s+([A-Z][A-Z0-9_]*)\s*(:\s*Kind\s*)?=\s*(\d{4,5})\b""")
        SourceTree.kotlinFiles(modules = SourceTree.LIBRARY_MODULES)
            .flatMap { file ->
                constant.findAll(file.readText())
                    .filter { it.groupValues[2].isNotEmpty() || "KIND" in it.groupValues[1] }
                    .map { it.groupValues[3].toInt() to "${file.name}:${it.groupValues[1]}" }
                    .toList()
            }
            .filter { (kind, _) -> kind in 9000..9999 || kind in 30000..39999 }
            .filter { (kind, _) -> kind !in standard }
            .groupBy({ it.first }, { it.second })
    }

    @Test
    fun `the scan finds the library's kinds`() {
        // If the pattern stopped matching, every other check here would pass on nothing.
        assertTrue(30320 in declared, "FROST's proposal kind; found ${declared.keys.sorted()}")
        assertTrue(9435 in declared, "a confederation statement kind")
        assertTrue(30370 in declared, "governance statement kind from giza-marmot-core")
    }

    @Test
    fun `every custom kind the library declares is in a reserved band`() {
        val outside = declared.filterKeys { !KindRegistry.isLibraryKind(it) }
        assertEquals(emptyMap(), outside, "reserve a band in KindRegistry and docs/kind-registry.md, or move the kind")
    }

    @Test
    fun `the collisions docs-kind-registry names are inside the bands`() {
        // Mantra's NIP-30303 kinds, which a host can no longer claim: renumbered in giza-library Phase 9b.
        listOf(30310, 30311, 30312, 30330, 30331, 30332).forEach { assertTrue(KindRegistry.isLibraryKind(it), "$it") }
        // Curare's curated lists are clear of them.
        listOf(31888, 31889, 31890).forEach { assertFalse(KindRegistry.isLibraryKind(it), "$it") }
    }

    @Test
    fun `the one kind the library reads two ways is written down`() {
        assertEquals(setOf(30330), KindRegistry.SHARED.keys)
        assertTrue(declared.getValue(30330).size >= 2, "both meanings are declared: ${declared[30330]}")
    }
}
