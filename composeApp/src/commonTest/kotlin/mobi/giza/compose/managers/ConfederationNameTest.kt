package mobi.giza.compose.managers

import kotlin.test.Test
import kotlin.test.assertEquals

/** A confederation's name, drawn in doubled braces (docs/group-name-braces.md, D10). */
class ConfederationNameTest {
    @Test
    fun `a name is drawn in doubled braces`() {
        assertEquals("{{Hellenic league}}", ConfederationName.display("Hellenic league"))
    }

    @Test
    fun `braces already around the name are not doubled again`() {
        listOf("League", "{League}", "{{League}}", "  {{ League }}  ").forEach {
            assertEquals("{{League}}", ConfederationName.display(it), "display($it)")
            assertEquals("League", ConfederationName.bare(it), "bare($it)")
        }
    }

    @Test
    fun `drawing a drawn name changes nothing`() {
        val once = ConfederationName.display("League")

        assertEquals(once, ConfederationName.display(once))
    }

    @Test
    fun `a leading hash or ampersand is part of a confederation's name`() {
        assertEquals("{{#1 league}}", ConfederationName.display("#1 league"))
        assertEquals("&Co", ConfederationName.bare("&Co"))
    }

    @Test
    fun `a real closing brace is kept`() {
        assertEquals("{{Set {a}}}", ConfederationName.display("Set {a}"))
    }

    @Test
    fun `a blank name is not given braces`() {
        assertEquals("", ConfederationName.display("   "))
        assertEquals("", ConfederationName.display(""))
    }
}
