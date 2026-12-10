package mobi.giza.bridge.e2e

import kotlin.test.Test
import kotlinx.coroutines.runBlocking

/**
 * The threshold-crypto ceremonies between headless clients: ChillDKG, then a 2-of-3 FROST
 * signature over a PR attestation. These are the flows a device can only run end to end
 * with peers, so the desktop fleet is where their corner cases are cheapest to reach.
 */
class CeremonyScenariosTest {

    @Test
    fun threeAgentsCompleteDkgAndTwoOfThreeSigning() = runBlocking {
        withScenario { scenario -> scenario.runDkgAndFrostCeremony() }
    }
}
