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

        private const val CIPHERSUITE = "Giza mints every group on MlsCiphersuite.DEFAULT"
        private const val WITNESS = "does not expose it"
        private const val QUIESCENCE = "quiescent is not modelled"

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
            "restart-delivery-faults.v1.json" to Status.PASSES,
            "three-client-message-exchange.v1.json" to Status.PASSES,
            // Pass since Giza renames a group (MarmotOutboundDao.renameGroup).
            "admin-handover.v1.json" to Status.PASSES,
            "admin-policy-update.v1.json" to Status.PASSES,
            "deferred-tick-catchup.v1.json" to Status.PASSES,
            "group-data-fork-recovery.v1.json" to Status.PASSES,
            "group-data-update.v1.json" to Status.PASSES,
            "group-profile-update.v1.json" to Status.PASSES,
            "fork-recovery-incident.v1.json" to Status.PASSES,
            "incremental-growth.v1.json" to Status.PASSES,
            "late-welcome-backfill.v1.json" to Status.PASSES,
            // Pass since a client's build can gain 0x800d, devices share an account, and a device can
            // remove its siblings (docs/account-devices-vectors.md).
            "account-devices-activation-loses-to-unsupported-invite.v1.json" to Status.PASSES,
            "account-devices-activation-needs-support.v1.json" to Status.PASSES,
            "account-devices-activation-wins-over-unsupported-invite.v1.json" to Status.PASSES,
            "account-devices-activation.v1.json" to Status.PASSES,
            "account-devices-founding.v1.json" to Status.PASSES,
            "account-devices-leaf-limit-boundary.v1.json" to Status.PASSES,
            "account-devices-sibling-mutual-removal-race.v1.json" to Status.PASSES,

            // Diverge: Giza does something else, on purpose or not. The README says which.
            // The founding Add installs at once (PublishBeforeApplyJvmTest); MDK rolls a founding
            // no relay took back to the creator alone at epoch 0.
            "publish-fail.v1.json" to Status.DIVERGES("observation was [alice, 1, 2, publish-fail"),
            // A member removed and invited again keeps its old room row, and the Welcome path
            // ignores a room the device already holds (NostrDao, "Chat Room already exists").
            "readd-after-eviction.v1.json" to Status.DIVERGES("carol is not in room"),
            // Runs since restart_client and the renames both landed. Bob's restart leaves no
            // contested pass for marmot-kmp to report, where MDK reports one at epoch 2.
            "route-equivalence.v1.json" to Status.DIVERGES("convergence_decision_mismatch: bob settled []"),
            // The right branch wins, and alice-phone reports no rule for it: the losing commit
            // removes alice-phone's own leaf, and marmot-kmp builds no candidate branch for a commit
            // that removes the local member, so only one branch is ranked. MDK ranks both.
            "account-devices-own-device-removal-loses-to-admin-remove.v1.json" to Status.DIVERGES("alice-phone settled [alice-phone: rule null at epoch 2]"),

            // Refused before the first step.
            "cross-route-own-commit-recovery.v1.json" to Status.REFUSED(QUIESCENCE),
            "convergence-committer-selected.v1.json" to Status.REFUSED(WITNESS),
            "convergence-witness-selected.v1.json" to Status.REFUSED(WITNESS),
            "convergence-incident.v1.json" to Status.REFUSED(WITNESS),
            "pq-native-founding-and-messaging.v1.json" to Status.REFUSED(CIPHERSUITE),
            "pq-reinit-0x0001-to-0x0020-convergence.v1.json" to Status.REFUSED(CIPHERSUITE),
        )
    }
}
