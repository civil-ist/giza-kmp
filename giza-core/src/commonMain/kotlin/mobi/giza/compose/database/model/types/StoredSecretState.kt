package mobi.giza.compose.database.model.types

/** Where a stored secret is, on this device (docs/group-stored-secrets.md). */
enum class StoredSecretState {
    /** Dealt; waiting for every holder to check their share. */
    DEALING,

    /** Every holder has; waiting for the group to sign the record. */
    AWAITING_RECORD,

    /** The group signed the record: the secret is held. */
    HELD,

    /** The group signed its retirement, and the shares are wiped. */
    RETIRED,

    /** A holder declined the deal, or it never finished. Nothing is held. */
    FAILED,
}
