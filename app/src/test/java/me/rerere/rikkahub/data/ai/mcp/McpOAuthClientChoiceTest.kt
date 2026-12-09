package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpOAuthClientChoiceTest {
    private val issuer = "https://auth.example.com"
    private val metadata = McpOAuthDiscoveryClient.AuthorizationServerMetadata(
        issuer = issuer,
        authorizationEndpoint = "$issuer/authorize",
        tokenEndpoint = "$issuer/token",
        registrationEndpoint = "$issuer/register",
    )
    private val registered = McpOAuthState(
        enabled = true,
        clientId = "dcr-client",
        clientSecret = "secret",
        tokenEndpoint = "$issuer/token",
        issuer = issuer,
        redirectUri = MCP_OAUTH_REDIRECT_URI,
    )

    private fun choose(
        existing: McpOAuthState?,
        meta: McpOAuthDiscoveryClient.AuthorizationServerMetadata = metadata,
        expectedIssuer: String = issuer,
    ) = chooseOAuthClient(existing, MCP_OAUTH_REDIRECT_URI, expectedIssuer, meta)

    @Test
    fun `reuses credentials bound to the same issuer`() {
        assertEquals(McpOAuthClientChoice.Reuse("dcr-client", "secret"), choose(registered))
    }

    @Test
    fun `re-registers when the authorization server changes`() {
        val other = "https://other.example.com"
        val otherMetadata = metadata.copy(
            issuer = other,
            tokenEndpoint = "$other/token",
            registrationEndpoint = "$other/register",
        )

        assertEquals(
            McpOAuthClientChoice.DynamicRegistration("$other/register"),
            choose(registered, otherMetadata, other),
        )
    }

    @Test
    fun `legacy state without issuer is reused only for the same token endpoint`() {
        val legacy = registered.copy(issuer = null)

        assertEquals(McpOAuthClientChoice.Reuse("dcr-client", "secret"), choose(legacy))
        assertEquals(
            McpOAuthClientChoice.DynamicRegistration("$issuer/register"),
            choose(legacy, metadata.copy(tokenEndpoint = "https://other.example.com/token")),
        )
    }

    @Test
    fun `does not reuse credentials registered for another redirect uri`() {
        val stale = registered.copy(redirectUri = "http://127.0.0.1:1234/callback")

        assertEquals(McpOAuthClientChoice.DynamicRegistration("$issuer/register"), choose(stale))
    }

    @Test
    fun `prefers client id metadata document over dynamic registration`() {
        val cimd = metadata.copy(clientIdMetadataDocumentSupported = true)

        assertEquals(McpOAuthClientChoice.ClientIdMetadataDocument, choose(null, cimd))
    }

    @Test
    fun `cimd client id is portable across authorization servers`() {
        val existing = registered.copy(
            clientId = MCP_OAUTH_CLIENT_METADATA_URL,
            clientSecret = null,
            issuer = "https://previous.example.com",
        )
        val cimd = metadata.copy(clientIdMetadataDocumentSupported = true)

        assertEquals(McpOAuthClientChoice.Reuse(MCP_OAUTH_CLIENT_METADATA_URL, null), choose(existing, cimd))
        // 授权服务器不再支持 CIMD 时退回动态注册
        assertEquals(McpOAuthClientChoice.DynamicRegistration("$issuer/register"), choose(existing))
    }

    @Test
    fun `fails without any registration mechanism`() {
        assertThrows(IllegalStateException::class.java) {
            choose(null, metadata.copy(registrationEndpoint = null))
        }
    }
}
