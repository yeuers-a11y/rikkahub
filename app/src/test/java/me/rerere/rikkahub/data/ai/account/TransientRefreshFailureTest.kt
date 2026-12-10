package me.rerere.rikkahub.data.ai.account

import kotlinx.serialization.SerializationException
import me.rerere.oauth.OAuthHttpStatusException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class TransientRefreshFailureTest {
    @Test
    fun `network failures and server errors are transient`() {
        assertTrue(UnknownHostException("auth.openai.com").isTransientRefreshFailure())
        assertTrue(SocketTimeoutException("timeout").isTransientRefreshFailure())
        assertTrue(OAuthHttpStatusException(503, "HTTP 503").isTransientRefreshFailure())
        assertTrue(OAuthHttpStatusException(429, "HTTP 429").isTransientRefreshFailure())
    }

    @Test
    fun `rejected refresh token means signing in again`() {
        assertFalse(OAuthHttpStatusException(400, "HTTP 400: invalid_grant").isTransientRefreshFailure())
        assertFalse(OAuthHttpStatusException(401, "HTTP 401").isTransientRefreshFailure())
        assertFalse(SerializationException("bad token response").isTransientRefreshFailure())
    }
}
