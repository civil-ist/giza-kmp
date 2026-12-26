package mobi.giza.compose.database.model.types

/** A request to open a stored secret (docs/group-stored-secrets.md, D9). */
enum class StoredSecretRecoveryState {
    /** Asked; waiting for t holders to answer. */
    REQUESTED,

    /** The requester's device combined t partials and opened it. */
    OPENED,

    /** Enough holders said no that it can never open. */
    DECLINED,

    /**
     * Shown once, on the requester's device, and the partials that opened it deleted: this
     * request opens nothing more, and seeing it again takes a new one (D11). Only the
     * requester's row reaches it; everyone else's stays [OPENED].
     */
    CLOSED,
}
