package mobi.giza.compose.database.model.types

/**
 * Where a [mobi.giza.compose.database.model.DkgSession]'s key came from.
 *
 * A dealt key is a secret a member stored with the group (docs/group-stored-secrets.md, D1).
 * It is a `DkgSession` row so that signing, generations and wiping all work on it unchanged,
 * and it is never the room's key: every query that answers "the room's key" or "a ceremony"
 * asks for [CEREMONY] only, and a dealt key is reached by its id alone.
 */
enum class KeyOrigin {
    /** Made by a ChillDKG ceremony: nobody ever held it whole. */
    CEREMONY,

    /** Split by a member who held it, and stored with the group. */
    DEALT,
}
