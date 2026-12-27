package dev.ide.android.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndiCodeWorkspaceProviderSecurityTest {
    @Test
    fun `accepts only the AndiCode package with matching signing identity`() {
        assertTrue(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode"),
                signaturesMatch = true,
            ),
        )
    }

    @Test
    fun `rejects a different package even when signatures match`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.example.untrusted"),
                signaturesMatch = true,
            ),
        )
    }

    @Test
    fun `rejects AndiCode package when signing identity does not match`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode"),
                signaturesMatch = false,
            ),
        )
    }

    @Test
    fun `rejects shared uid containing AndiCode when signatures do not match`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode", "com.example.other"),
                signaturesMatch = false,
            ),
        )
    }
}
