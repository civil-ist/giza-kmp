package mobi.giza.compose.repository.model

/**
 * How a keyed room needs the group's signature for its changes. Every keyed room
 * Giza makes is born needing it (docs/remove-convenient-groups.md, "After the
 * build"); a room with no state saying so -- one made before that -- has none.
 * docs/member-admin-promotion.md, R2.
 */
sealed interface GovernanceStatus {
    /** Every change is proposed, signed by the group, and only then applied. */
    data class Governed(val minimumAdmins: Int) : GovernanceStatus
}
