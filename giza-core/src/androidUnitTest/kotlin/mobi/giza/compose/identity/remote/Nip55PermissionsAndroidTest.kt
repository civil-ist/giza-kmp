package mobi.giza.compose.identity.remote

import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Nip55PermissionsAndroidTest {

    @Test
    fun `DEFAULT_PERMISSIONS mirrors RemoteSignerPool signed event kinds and includes NIP-44 and get_public_key`() {
        val perms = Nip55AndroidBridge.DEFAULT_PERMISSIONS

        assertTrue(perms.any { it.type == CommandType.GET_PUBLIC_KEY && it.kind == null })
        assertTrue(perms.any { it.type == CommandType.NIP44_ENCRYPT && it.kind == null })
        assertTrue(perms.any { it.type == CommandType.NIP44_DECRYPT && it.kind == null })

        val signedKinds = perms
            .filter { it.type == CommandType.SIGN_EVENT }
            .mapNotNull { it.kind }

        assertEquals(RemoteSignerPool.DEFAULT_SIGNED_EVENT_KINDS, signedKinds)
        assertFalse(443 in signedKinds, "KeyPackage kind must be 30443, not 443")
        assertTrue(30443 in signedKinds)
        assertTrue(450 in signedKinds)
        assertTrue(setOf(30381, 30382, 30384, 30385, 30387).all { it in signedKinds })
        assertTrue(setOf(30390, 30391, 30392, 30393, 30394, 30395, 30399).all { it in signedKinds })
        assertTrue((25050..25055).all { it in signedKinds }, "NIP-AC call signals, one prompt per call otherwise")
    }
}
