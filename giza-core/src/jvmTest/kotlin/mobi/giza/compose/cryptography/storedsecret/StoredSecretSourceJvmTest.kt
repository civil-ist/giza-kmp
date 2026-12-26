package mobi.giza.compose.cryptography.storedsecret

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * D10 of docs/group-stored-secrets.md, as a test: nothing that handles a stored secret can put
 * its shares back together. Combining shares takes Lagrange coefficients as scalars; the only
 * coefficients the app has scale points (`Lagrange.Coefficient.scale`), through
 * `ThresholdEcdh.combine`, which is how a recovery opens a capsule without a share moving.
 */
class StoredSecretSourceJvmTest {
    private val root = File("src").takeIf { it.resolve("commonMain").isDirectory } ?: File("giza-core/src")
    private val base = root.resolve("commonMain/kotlin/mobi/giza/compose")

    private val sources: Map<String, String> =
        (base.resolve("cryptography/storedsecret").listFiles { f -> f.extension == "kt" }!!.toList() +
            listOf("StoredSecretManager.kt", "StoredSecretRecoveryManager.kt", "StoredSecretRefusal.kt").map { base.resolve("managers/$it") })
            .associate { it.name to it.readText() }

    @Test
    fun `no stored-secret source combines shares`() {
        assertTrue(sources.size >= 4)
        sources.forEach { (name, text) ->
            assertFalse("Lagrange." in text, "$name computes Lagrange coefficients")
            assertFalse("Scalars." in text, "$name does scalar arithmetic over ids")
            assertFalse(Regex("""Coefficient\(""").containsMatchIn(text), "$name builds a coefficient")
        }
    }

    @Test
    fun `only the dealer reads a whole list of shares, and only to hand them out`() {
        sources.forEach { (name, text) ->
            if (name == "SecretDealer.kt" || name == "StoredSecretManager.kt") return@forEach
            assertFalse("secretShares" in text, "$name reads a list of shares")
        }
    }
}
