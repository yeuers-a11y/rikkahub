package me.rerere.oauth

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OAuthIssuerValidationTest {
    private val issuer = "https://auth.example.com"

    @Test
    fun `matching iss passes`() {
        assertNull(validateAuthorizationResponseIssuer(issuer, issuer, issParameterSupported = true))
        assertNull(validateAuthorizationResponseIssuer(issuer, issuer, issParameterSupported = false))
    }

    @Test
    fun `mismatched iss is rejected even if server does not advertise support`() {
        assertNotNull(validateAuthorizationResponseIssuer(issuer, "https://evil.example.com", true))
        assertNotNull(validateAuthorizationResponseIssuer(issuer, "https://evil.example.com", false))
        // 精确比较：尾部斜杠也算不一致
        assertNotNull(validateAuthorizationResponseIssuer(issuer, "$issuer/", false))
    }

    @Test
    fun `missing iss is rejected only when server advertises support`() {
        assertNotNull(validateAuthorizationResponseIssuer(issuer, null, issParameterSupported = true))
        assertNull(validateAuthorizationResponseIssuer(issuer, null, issParameterSupported = false))
    }
}
