package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.BooleanSchema
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestFormParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestURLParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.EnumOption
import io.modelcontextprotocol.kotlin.sdk.types.IntegerSchema
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.StringSchemaFormat
import io.modelcontextprotocol.kotlin.sdk.types.TitledSingleSelectEnumSchema
import io.modelcontextprotocol.kotlin.sdk.types.UntitledMultiSelectEnumSchema
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class McpElicitationTest {
    private val serverId = Uuid.random()

    private val formRequest = ElicitRequest(
        ElicitRequestFormParams(
            message = "Book a table",
            requestedSchema = ElicitRequestParams.RequestedSchema(
                properties = mapOf(
                    "email" to StringSchema(title = "Email", format = StringSchemaFormat.Email),
                    "guests" to IntegerSchema(title = "Guests", minimum = 1, maximum = 8, default = 2),
                    "outdoor" to BooleanSchema(title = "Outdoor"),
                    "time" to TitledSingleSelectEnumSchema(
                        title = "Time",
                        oneOf = listOf(EnumOption("18", "6 PM"), EnumOption("20", "8 PM")),
                    ),
                    "diet" to UntitledMultiSelectEnumSchema(
                        title = "Diet",
                        items = UntitledMultiSelectEnumSchema.Items(listOf("vegan", "halal", "kosher")),
                        maxItems = 2,
                    ),
                ),
                required = listOf("email", "time"),
            ),
        )
    )

    private fun formFields(): List<McpElicitationField> {
        val elicitation = formRequest.toMcpElicitation(serverId, "Restaurant")
        return (elicitation.mode as McpElicitation.Mode.Form).fields
    }

    @Test
    fun `form request is converted into typed fields`() {
        val elicitation = formRequest.toMcpElicitation(serverId, "Restaurant")
        assertEquals("Book a table", elicitation.message)
        assertEquals("Restaurant", elicitation.serverName)

        val fields = formFields().associateBy { it.key }
        val email = fields.getValue("email") as McpElicitationField.Text
        assertTrue(email.required)
        assertEquals(McpElicitationField.Text.Format.EMAIL, email.format)
        val guests = fields.getValue("guests") as McpElicitationField.Number
        assertTrue(guests.integer)
        assertEquals("2", guests.initialValue())
        val time = fields.getValue("time") as McpElicitationField.SingleSelect
        assertEquals(listOf("6 PM", "8 PM"), time.options.map { it.label })
        assertTrue(fields.getValue("diet") is McpElicitationField.MultiSelect)
        assertTrue(fields.getValue("outdoor") is McpElicitationField.Toggle)
    }

    @Test
    fun `url request keeps the target host`() {
        val request = ElicitRequest(
            ElicitRequestURLParams(
                message = "Connect your account",
                elicitationId = "e1",
                url = "https://auth.example.com/connect?x=1",
            )
        )
        val mode = request.toMcpElicitation(serverId, "Demo").mode as McpElicitation.Mode.Url
        assertEquals("auth.example.com", mode.host)
    }

    @Test
    fun `validation reports field errors`() {
        val fields = formFields().associateBy { it.key }
        assertEquals(McpElicitationFieldError.Required, fields.getValue("email").validate(""))
        assertEquals(McpElicitationFieldError.InvalidEmail, fields.getValue("email").validate("nope"))
        assertNull(fields.getValue("email").validate("a@b.co"))
        assertEquals(McpElicitationFieldError.NotInteger, fields.getValue("guests").validate("2.5"))
        assertEquals(McpElicitationFieldError.AboveMaximum("8"), fields.getValue("guests").validate("9"))
        assertEquals(McpElicitationFieldError.Required, fields.getValue("time").validate(null))
        assertEquals(McpElicitationFieldError.MaxItems(2), fields.getValue("diet").validate(setOf("a", "b", "c")))
        assertNull(fields.getValue("diet").validate(emptySet<String>()))
    }

    @Test
    fun `content is built from valid input and omits empty optional fields`() {
        val fields = formFields()
        val values = fields.associate { it.key to it.initialValue() }.toMutableMap()
        // 必填项未填时不提交
        assertNull(buildElicitationContent(fields, values))

        values["email"] = "a@b.co"
        values["time"] = "20"
        values["diet"] = setOf("kosher", "vegan")
        val content = buildElicitationContent(fields, values)!!

        assertEquals(JsonPrimitive("a@b.co"), content["email"])
        assertEquals(JsonPrimitive(2L), content["guests"])
        assertEquals(JsonPrimitive(false), content["outdoor"])
        assertEquals(JsonPrimitive("20"), content["time"])
        // 多选按选项原顺序输出
        assertEquals(JsonArray(listOf(JsonPrimitive("vegan"), JsonPrimitive("kosher"))), content["diet"])

        values["guests"] = ""
        assertNull(buildElicitationContent(fields, values)!!["guests"])
    }

    @Test
    fun `response maps to sdk result`() {
        val content = JsonObject(mapOf("a" to JsonPrimitive(1)))
        assertEquals(
            ElicitResult(ElicitResult.Action.Accept, content),
            McpElicitationResponse.Accept(content).toElicitResult(),
        )
        assertEquals(ElicitResult.Action.Decline, McpElicitationResponse.Decline.toElicitResult().action)
        assertEquals(ElicitResult.Action.Cancel, McpElicitationResponse.Cancel.toElicitResult().action)
    }

    @Test
    fun `broker hands the request to the ui and returns the answer`() = runTest {
        val broker = McpElicitationBroker()
        val elicitation = formRequest.toMcpElicitation(serverId, "Restaurant")
        val answer = async { broker.request(elicitation) }
        runCurrent()
        assertEquals(listOf(elicitation), broker.pending.value)

        broker.respond(elicitation.id, McpElicitationResponse.Decline)
        assertEquals(McpElicitationResponse.Decline, answer.await())
        assertTrue(broker.pending.value.isEmpty())
    }

    @Test
    fun `broker cancels unanswered requests after the timeout`() = runTest {
        val broker = McpElicitationBroker(timeout = 1.minutes)
        val answer = async { broker.request(formRequest.toMcpElicitation(serverId, "Restaurant")) }
        advanceTimeBy(2.minutes)
        assertEquals(McpElicitationResponse.Cancel, answer.await())
        assertTrue(broker.pending.value.isEmpty())
    }

    @Test
    fun `removing a server cancels its pending requests`() = runTest {
        val broker = McpElicitationBroker()
        val answer = async { broker.request(formRequest.toMcpElicitation(serverId, "Restaurant")) }
        runCurrent()
        broker.cancelAll(serverId)
        assertEquals(McpElicitationResponse.Cancel, answer.await())
    }
}
