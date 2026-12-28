package dev.ide.android.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndiCodeWorkspaceProviderSecurityTest {
    @Test
    fun `accepts only the AndiCode package with the pinned certificate`() {
        val certificate = "9e1a97023fe651a1168a067f40d8a29ccdf82b5072f6515739ad5c3466526a71"
        assertTrue(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode"),
                certificateSha256 = setOf(certificate),
            ),
        )
    }

    @Test
    fun `rejects a different package even when signatures match`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.example.untrusted"),
                certificateSha256 = setOf("9e1a97023fe651a1168a067f40d8a29ccdf82b5072f6515739ad5c3466526a71"),
            ),
        )
    }

    @Test
    fun `rejects AndiCode package when signing identity does not match`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode"),
                certificateSha256 = setOf("00".repeat(32)),
            ),
        )
    }

    @Test
    fun `rejects shared uid containing AndiCode when certificate is not pinned`() {
        assertFalse(
            isTrustedAndiCodeCaller(
                uidPackages = setOf("com.yugahashimoto.andcode", "com.example.other"),
                certificateSha256 = setOf("00".repeat(32)),
            ),
        )
    }
}
