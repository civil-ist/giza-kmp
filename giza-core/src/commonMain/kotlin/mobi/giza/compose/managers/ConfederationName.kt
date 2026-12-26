package mobi.giza.compose.managers

/**
 * How a confederation's name is drawn: `Hellenic league`, drawn `{{Hellenic league}}`.
 *
 * A confederation is a group of groups (docs/confederation.md), and its name is drawn
 * with one more pair of braces than a group's ([MarmotGroupName]), so the two never look
 * alike in a transcript line or a list. docs/group-name-braces.md, D10.
 *
 * The braces are drawn, never stored -- and a confederation's name must never be
 * normalised once it exists. It is signed into the proposal and the charter, and
 * `ConfederationSigningManager` and `ConfederationChangeRefusal` compare those copies
 * byte for byte: rewriting one would make a valid charter look tampered with. So [bare]
 * is applied in one place only, where a name is typed and before it is signed.
 *
 * Unlike a group's, a confederation's name never carried a mark, so a leading `#` or `&`
 * in one is part of the name and is kept. Only braces come off.
 */
object ConfederationName {
    /** Drawn before the name, and shown in the name field before what is typed. */
    const val PREFIX = "{{"

    /** Drawn after the name, and shown at the trailing edge of the name field. */
    const val SUFFIX = "}}"

    private val NO_MARKS = CharArray(0)

    /**
     * [name] without the braces somebody typed around it, or surrounding space. For a name
     * being *proposed* only: never apply it to a name that has been received or signed.
     */
    fun bare(name: String): String = NameMarks.strip(name, NO_MARKS).ifEmpty { name.trim() }

    /**
     * [name] as it is drawn: `{{` + the name + `}}`. Braces already around the name are
     * taken off first, so drawing twice changes nothing. A blank name is not given braces.
     */
    fun display(name: String): String {
        val bare = NameMarks.strip(name, NO_MARKS)
        return if (bare.isEmpty()) name.trim() else PREFIX + bare + SUFFIX
    }
}
