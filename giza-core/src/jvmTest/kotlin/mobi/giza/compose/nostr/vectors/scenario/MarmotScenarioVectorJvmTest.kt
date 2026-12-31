package mobi.giza.compose.nostr.vectors.scenario

import kotlin.test.Test
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * MDK's portable scenario vectors, run against Giza. docs/tools/marmot-vectors/README.md.
 *
 * Every vector is one case, and every case is pinned to what it does today -- [Status.PASSES],
 * [Status.REFUSED] before its first step for a capability Giza lacks, or [Status.DIVERGES] at a
 * named step or outcome -- so a change in either direction fails: an app change that breaks a
 * passing vector, and one that makes a refused or diverging vector pass, which should move its
 * pin and its line in the README.
 */
@RunWith(Parameterized::class)
class MarmotScenarioVectorJvmTest(private val file: String) {

    internal sealed interface Status {
        object PASSES : Status
        /** Refused before the first step; [because] is in one of the refusals. */
        data class REFUSED(val because: String) : Status
        /** Runs, and fails where [at] says -- a substring of the step failure or an outcome mismatch. */
        data class DIVERGES(val at: String) : Status
    }

    @Test
    fun `the vector ends where its pin says`() = runBlocking {
        val vector = ScenarioVector.all().single { it.file == file }
        val actual = outcome(vector)
        val expected = EXPECTED[file] ?: fail("$file has no pin; it ${actual.summary}")
        when (expected) {
            Status.PASSES -> if (actual !is Outcome.Passed) fail("$file was pinned to pass, and ${actual.summary}")
            is Status.REFUSED -> if (actual !is Outcome.Refused || actual.reasons.none { expected.because in it }) {
                fail("$file was pinned as refused for \"${expected.because}\", and ${actual.summary}")
            }
            is Status.DIVERGES -> if (actual !is Outcome.Failed || expected.at !in actual.detail) {
                fail("$file was pinned to diverge at \"${expected.at}\", and ${actual.summary}")
            }
        }
    }

    private sealed interface Outcome {
        val summary: String

        object Passed : Outcome {
            override val summary = "passes"
        }

        class Refused(val reasons: List<String>) : Outcome {
            override val summary get() = "is refused: $reasons"
        }

        class Failed(val detail: String) : Outcome {
            override val summary get() = "fails: $detail"
        }
    }

    private suspend fun outcome(vector: ScenarioVector): Outcome {
        val refusals = ScenarioCapabilities.refusals(vector)
        if (refusals.isNotEmpty()) return Outcome.Refused(refusals)
        val runner = GizaScenarioRunner(vector)
        val trace = runner.run()
        runner.failure?.let { return Outcome.Failed(it) }
        val failures = ScenarioExpectations.check(vector, trace)
        if (failures.isNotEmpty()) return Outcome.Failed(failures.joinToString("; ") { "${it.kind}: ${it.message}" })
        return Outcome.Passed
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun vectors(): List<String> = ScenarioVector.all().map { it.file }

        private const val RENAME = "Giza has no operation that renames a group"
        private const val ACCOUNT_DEVICES = "Giza's supported components are fixed per build"
        private const val CIPHERSUITE = "Giza mints every group on MlsCiphersuite.DEFAULT"
        private const val WITNESS = "does not expose it"
        private const val RELAUNCH = "no relaunch seam"

        internal val EXPECTED: Map<String, Status> = mapOf(
            // Pass: run as MDK's engine harness runs them, every outcome met.
            "concurrent-invite-fork-recovery.v1.json" to Status.PASSES,
            "conversation.v1.json" to Status.PASSES,
            "current-profile-required-set.v1.json" to Status.PASSES,
            "delayed-past-epoch-app-message.v1.json" to Status.PASSES,
            "drop-queued.v1.json" to Status.PASSES,
            "invite-member.v1.json" to Status.PASSES,
            "invite-publish-fail.v1.json" to Status.PASSES,
            "latecomer-forward-secrecy.v1.json" to Status.PASSES,
            "leaver-removal-secrecy.v1.json" to Status.PASSES,
            "membership-fork-recovery-incident.v1.json" to Status.PASSES,
            "multigroup-isolation.v1.json" to Status.PASSES,
            "partition-clear-leave.v1.json" to Status.PASSES,
            "queue-faults.v1.json" to Status.PASSES,
            "three-client-message-exchange.v1.json" to Status.PASSES,

            // Diverge: Giza does something else, on purpose or not. The README says which.
            // On purpose. MDK generates this vector on its legacy profile, whose create stays
            // pending until a Welcome is acknowledged and rolls back to epoch 0 when none is.
            // MDK's current profile makes the founding canonical at once, with no pending to
            // acknowledge (cgka-engine group_lifecycle.rs), and so does Giza
            // (PublishBeforeApplyJvmTest).
            "publish-fail.v1.json" to Status.DIVERGES("observation was [alice, 1, 2, publish-fail"),
            // A member removed and invited again keeps its old room row, and the Welcome path
            // ignores a room the device already holds (NostrDao, "Chat Room already exists").
            "readd-after-eviction.v1.json" to Status.DIVERGES("carol is not in room"),

            // Refused before the first step.
            "admin-handover.v1.json" to Status.REFUSED(RENAME),
            "admin-policy-update.v1.json" to Status.REFUSED(RENAME),
            "deferred-tick-catchup.v1.json" to Status.REFUSED(RENAME),
            "group-data-fork-recovery.v1.json" to Status.REFUSED(RENAME),
            "group-data-update.v1.json" to Status.REFUSED(RENAME),
            "group-profile-update.v1.json" to Status.REFUSED(RENAME),
            "fork-recovery-incident.v1.json" to Status.REFUSED(RENAME),
            "incremental-growth.v1.json" to Status.REFUSED(RENAME),
            "late-welcome-backfill.v1.json" to Status.REFUSED(RENAME),
            "route-equivalence.v1.json" to Status.REFUSED(RENAME),
            "cross-route-own-commit-recovery.v1.json" to Status.REFUSED(RENAME),
            "restart-delivery-faults.v1.json" to Status.REFUSED(RELAUNCH),
            "convergence-committer-selected.v1.json" to Status.REFUSED(WITNESS),
            "convergence-witness-selected.v1.json" to Status.REFUSED(WITNESS),
            "convergence-incident.v1.json" to Status.REFUSED(WITNESS),
            "account-devices-activation-loses-to-unsupported-invite.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-activation-needs-support.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-activation-wins-over-unsupported-invite.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-activation.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-founding.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-leaf-limit-boundary.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-own-device-removal-loses-to-admin-remove.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "account-devices-sibling-mutual-removal-race.v1.json" to Status.REFUSED(ACCOUNT_DEVICES),
            "pq-native-founding-and-messaging.v1.json" to Status.REFUSED(CIPHERSUITE),
            "pq-reinit-0x0001-to-0x0020-convergence.v1.json" to Status.REFUSED(CIPHERSUITE),
        )
    }
}
