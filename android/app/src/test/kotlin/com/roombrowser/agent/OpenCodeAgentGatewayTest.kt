package com.roombrowser.agent

import com.google.common.truth.Truth.assertThat
import com.roombrowser.domain.agent.AgentHttpException
import com.roombrowser.domain.agent.AgentTools
import com.roombrowser.domain.agent.ChatMessage
import com.roombrowser.domain.agent.ChatRequest
import com.roombrowser.domain.agent.StreamEvent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/**
 * JVM tests for the OpenCode (opencode serve) gateway against a real local
 * HTTP server: session creation, delta messaging (only unsent messages are
 * posted), polled assistant replies with text tool-call extraction, the
 * /provider model list and timeout behavior.
 */
class OpenCodeAgentGatewayTest {

    private lateinit var server: MockWebServer
    private lateinit var gateway: OpenCodeAgentGateway

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        gateway = OpenCodeAgentGateway(
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "test-key",
            pollIntervalMs = 25,
            pollTotalMs = 5000
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sessionMessagesJson(vararg messages: String): String =
        """{"items":[${messages.joinToString(",")}]}"""

    private fun msg(id: String, role: String, text: String): String {
        val quoted = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        return """{"id":"$id","role":"$role","parts":[{"type":"text","text":"$quoted"}]}"""
    }

    @Test
    fun `tool call round trip then final answer`() = runTest {
        val toolReply = """
            Opening the page now.
            ```json
            {"tool_calls":[{"function":{"name":"navigate","arguments":{"url":"https://example.com"}}}]}
            ```
        """.trimIndent()

        // 1st chat(): v2 probe (POST /api/session) answers 404 → v1 chain:
        // create session → post message → poll once (tool block completes
        // immediately, no stability wait needed).
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody("""{"id":"s1"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(
            MockResponse().setBody(
                sessionMessagesJson(
                    msg("u1", "user", "open example.com"),
                    msg("a1", "assistant", toolReply)
                )
            )
        )

        val first = gateway.chat(
            ChatRequest(
                model = "anthropic/claude-sonnet-4",
                messages = mutableListOf(
                    ChatMessage(role = "system", content = "You are helpful."),
                    ChatMessage(role = "user", content = "open example.com")
                ),
                stream = true,
                tools = AgentTools.toolDefs()
            ),
            events = {}
        )

        assertThat(first.toolCalls).isNotNull()
        assertThat(first.toolCalls!!.size).isEqualTo(1)
        assertThat(first.toolCalls!![0].function.name).isEqualTo("navigate")
        assertThat(first.toolCalls!![0].function.arguments)
            .isEqualTo("""{"url":"https://example.com"}""")
        assertThat(first.content).isEqualTo("Opening the page now.")

        val probe = server.takeRequest()
        assertThat(probe.path).isEqualTo("/api/session")
        val createRequest = server.takeRequest()
        assertThat(createRequest.path).isEqualTo("/session")
        // v1 servers still accept the Basic scheme (user "opencode").
        assertThat(createRequest.getHeader("Authorization")).isEqualTo(
            "Basic " + java.util.Base64.getEncoder().encodeToString("opencode:test-key".toByteArray())
        )
        assertThat(createRequest.body.readUtf8()).contains("\"title\"")

        val post1 = server.takeRequest()
        assertThat(post1.path).isEqualTo("/session/s1/message")
        val post1Body = post1.body.readUtf8()
        assertThat(post1Body).contains("\"providerID\":\"anthropic\"")
        assertThat(post1Body).contains("\"modelID\":\"claude-sonnet-4\"")
        // First message of the session carries the text-tool protocol briefing.
        assertThat(post1Body).contains("TEXT-BASED tool-call protocol")
        // The tool catalogue is embedded (JSON-escaped inside the text part).
        assertThat(post1Body).contains("navigate")
        assertThat(post1Body).contains("search_web")
        server.takeRequest() // poll GET

        // 2nd chat(): v1 already selected — no probe; only the delta (assistant + tool result) is posted.
        server.enqueue(MockResponse().setBody("{}"))
        repeat(4) {
            server.enqueue(
                MockResponse().setBody(
                    sessionMessagesJson(
                        msg("u1", "user", "open example.com"),
                        msg("a1", "assistant", toolReply),
                        msg("a2", "assistant", "The page is open. Task complete.")
                    )
                )
            )
        }

        val streamed = StringBuilder()
        val second = gateway.chat(
            ChatRequest(
                model = "anthropic/claude-sonnet-4",
                messages = mutableListOf(
                    ChatMessage(role = "system", content = "You are helpful."),
                    ChatMessage(role = "user", content = "open example.com"),
                    first,
                    ChatMessage(role = "tool", content = "OK: navigated", toolCallId = first.toolCalls!![0].id)
                ),
                stream = true,
                tools = AgentTools.toolDefs()
            ),
            events = { if (it is StreamEvent.Text) streamed.append(it.text) }
        )

        assertThat(second.toolCalls).isNull()
        assertThat(second.content).isEqualTo("The page is open. Task complete.")
        assertThat(streamed.toString()).isEqualTo("The page is open. Task complete.")

        val post2 = server.takeRequest()
        val post2Body = post2.body.readUtf8()
        assertThat(post2Body).contains("TOOL RESULT (text_0):")
        assertThat(post2Body).contains("OK: navigated")
        // Nothing before the delta is re-sent.
        assertThat(post2Body).doesNotContain("SYSTEM:\nYou are helpful.")
    }

    @Test
    fun `listModels flattens provider slash model ids`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setBody(
                """[{"id":"anthropic","models":[{"id":"claude-sonnet-4"}]},{"id":"opencode","models":[{"id":"dev"}]}]"""
            )
        )
        val models = gateway.listModels()
        assertThat(models).containsExactly("anthropic/claude-sonnet-4", "opencode/dev").inOrder()
        assertThat(server.takeRequest().path).isEqualTo("/api/model")
        assertThat(server.takeRequest().path).isEqualTo("/provider")
    }

    @Test
    fun `listModels falls back to config providers endpoint`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setBody("""{"groq":{"models":{"llama-3.3-70b":{}}}}""")
        )
        val models = gateway.listModels()
        assertThat(models).containsExactly("groq/llama-3.3-70b")
        assertThat(server.takeRequest().path).isEqualTo("/api/model")
        assertThat(server.takeRequest().path).isEqualTo("/provider")
        assertThat(server.takeRequest().path).isEqualTo("/config/providers")
    }

    @Test
    fun `v2 api - session prompt sse stream and models`() = runTest {
        // create (v2 envelope {data:{id}}) → per-session model switch → prompt
        // → SSE /api/event with live deltas + execution.succeeded → settle
        // from the transcript. The model switch fires BEFORE the prompt, so
        // its mock sits between the two.
        server.enqueue(MockResponse().setBody("""{"data":{"id":"s2"}}"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("""{"data":{"type":"user"}}"""))
        val sse = "data: {\"type\":\"server.connected\",\"data\":{}}\n\n" +
            "data: {\"type\":\"session.text.delta\",\"data\":{\"delta\":\"Hello \"}}\n\n" +
            "data: {\"type\":\"session.text.delta\",\"data\":{\"delta\":\"there\"}}\n\n" +
            "data: {\"type\":\"session.execution.succeeded\",\"data\":{\"sessionID\":\"s2\"}}\n\n"
        server.enqueue(MockResponse().setBody(sse).setHeader("Content-Type", "text/event-stream"))
        server.enqueue(MockResponse().setBody(
            """{"data":[{"type":"user","id":"u1"},{"type":"assistant","id":"a1","content":[{"type":"text","text":"Hello there"}],"tokens":{"input":10,"output":3}}]}"""
        ))

        val streamed = StringBuilder()
        val reply = gateway.chat(
            ChatRequest(
                model = "anthropic/claude-sonnet-5",
                messages = mutableListOf(ChatMessage(role = "user", content = "hi")),
                stream = true
            ),
            events = { if (it is StreamEvent.Text) streamed.append(it.text) }
        )
        assertThat(streamed.toString()).isEqualTo("Hello there")
        assertThat(reply.content).isEqualTo("Hello there")

        assertThat(server.takeRequest().path).isEqualTo("/api/session")
        assertThat(server.takeRequest().path).isEqualTo("/api/session/s2/model")
        val prompt = server.takeRequest()
        assertThat(prompt.path).isEqualTo("/api/session/s2/prompt")
        assertThat(prompt.getHeader("Authorization")).isEqualTo(
            "Basic " + java.util.Base64.getEncoder().encodeToString("opencode:test-key".toByteArray())
        )
        // The body carries the tool-protocol intro + "hi" in ONE text field.
        assertThat(prompt.body.readUtf8()).contains("hi")
        assertThat(server.takeRequest().path).isEqualTo("/api/event")

        // models straight from GET /api/model.
        server.enqueue(MockResponse().setBody(
            """{"data":[{"providerID":"anthropic","modelID":"claude-sonnet-5"},{"providerID":"opencode","modelID":"dev"}]}"""
        ))
        assertThat(gateway.listModels())
            .containsExactly("anthropic/claude-sonnet-5", "opencode/dev").inOrder()
    }

    @Test
    fun `times out when no assistant reply appears`() = runTest {
        val timeoutGateway = OpenCodeAgentGateway(
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "",
            pollIntervalMs = 10,
            pollTotalMs = 300
        )
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setBody("""{"id":"s1"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        repeat(60) { server.enqueue(MockResponse().setBody("""{"items":[]}""")) }

        val thrown = assertThrows(AgentHttpException::class.java) {
            kotlinx.coroutines.runBlocking {
                timeoutGateway.chat(
                    ChatRequest(
                        model = "opencode/dev",
                        messages = mutableListOf(ChatMessage(role = "user", content = "hi")),
                        stream = true
                    ),
                    events = {}
                )
            }
        }
        assertThat(thrown.message).contains("did not produce an assistant reply")
    }

    @Test
    fun `v2 create body carries the configured agent`() = runTest {
        val planned = OpenCodeAgentGateway(
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "test-key",
            agent = "plan",
            pollIntervalMs = 25,
            pollTotalMs = 5000
        )
        // model has no "/" → no per-session model switch between create and prompt.
        server.enqueue(MockResponse().setBody("""{"data":{"id":"s9"}}"""))
        server.enqueue(MockResponse().setBody("""{"data":{"type":"user"}}"""))
        val sse = "data: {\"type\":\"session.execution.succeeded\",\"data\":{\"sessionID\":\"s9\"}}\n\n"
        server.enqueue(MockResponse().setBody(sse).setHeader("Content-Type", "text/event-stream"))
        server.enqueue(MockResponse().setBody(
            """{"data":[{"type":"assistant","id":"a9","content":[{"type":"text","text":"planned"}]}]}"""
        ))

        val reply = planned.chat(
            ChatRequest(model = "dev", messages = mutableListOf(ChatMessage(role = "user", content = "go"))),
            events = {}
        )
        assertThat(reply.content).isEqualTo("planned")

        val create = server.takeRequest()
        assertThat(create.path).isEqualTo("/api/session")
        assertThat(create.body.readUtf8()).contains("\"agent\":\"plan\"")
    }

    @Test
    fun `resumed server session adopts the id skips the intro and switches agent`() = runTest {
        val resumed = OpenCodeAgentGateway(
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "test-key",
            agent = "plan",
            resumeSessionId = "ses_old",
            pollIntervalMs = 25,
            pollTotalMs = 5000
        )
        // Adoption posts the agent switch FIRST (no session create), then the
        // v2 prompt, then the SSE follow, then the transcript settle.
        server.enqueue(MockResponse().setBody("{}")) // POST /api/session/ses_old/agent
        server.enqueue(MockResponse().setBody("""{"data":{"type":"user"}}""")) // prompt
        val sse = "data: {\"type\":\"session.execution.succeeded\",\"data\":{\"sessionID\":\"ses_old\"}}\n\n"
        server.enqueue(MockResponse().setBody(sse).setHeader("Content-Type", "text/event-stream"))
        server.enqueue(MockResponse().setBody(
            """{"data":[{"type":"assistant","id":"a_old","content":[{"type":"text","text":"resumed answer"}]}]}"""
        ))

        val reply = resumed.chat(
            ChatRequest(
                model = "dev",
                messages = mutableListOf(
                    ChatMessage(role = "system", content = "You are helpful."),
                    ChatMessage(role = "user", content = "old request text"),
                    ChatMessage(role = "assistant", content = "old answer"),
                    ChatMessage(role = "user", content = "continue please")
                )
            ),
            events = {}
        )
        assertThat(reply.content).isEqualTo("resumed answer")

        val switch = server.takeRequest()
        assertThat(switch.path).isEqualTo("/api/session/ses_old/agent")
        assertThat(switch.body.readUtf8()).contains("\"agent\":\"plan\"")
        val prompt = server.takeRequest()
        assertThat(prompt.path).isEqualTo("/api/session/ses_old/prompt")
        val body = prompt.body.readUtf8()
        // No replay: the server session already holds its own context, so the
        // intro and every older message stay home — only the newest text goes.
        assertThat(body).doesNotContain("TEXT-BASED tool-call protocol")
        assertThat(body).doesNotContain("old request text")
        assertThat(body).contains("continue please")
        assertThat(server.takeRequest().path).isEqualTo("/api/event")
        // The transcript settle asks the server for ascending order — the
        // query is part of the wire, so assert it whole.
        assertThat(server.takeRequest().path).isEqualTo("/api/session/ses_old/message?order=asc")
    }

    @Test
    fun `permission asked is surfaced and answered on the reply endpoint`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":{"id":"s3"}}"""))
        server.enqueue(MockResponse().setBody("""{"data":{"type":"user"}}"""))
        val sse = "data: {\"type\":\"permission.asked\",\"data\":{\"id\":\"per_1\",\"sessionID\":\"s3\",\"action\":\"shell\",\"resources\":[\"git push origin main\"],\"message\":\"Allow shell command?\"}}\n\n" +
            "data: {\"type\":\"permission.replied\",\"data\":{\"sessionID\":\"s3\"}}\n\n" +
            "data: {\"type\":\"session.execution.succeeded\",\"data\":{\"sessionID\":\"s3\"}}\n\n"
        server.enqueue(MockResponse().setBody(sse).setHeader("Content-Type", "text/event-stream"))
        server.enqueue(MockResponse().setResponseCode(204)) // the reply POST
        server.enqueue(MockResponse().setBody(
            """{"data":[{"type":"assistant","id":"a3","content":[{"type":"text","text":"approved"}]}]}"""
        ))

        var asked: StreamEvent.Permission? = null
        val reply = gateway.chat(
            ChatRequest(model = "dev", messages = mutableListOf(ChatMessage(role = "user", content = "push it"))),
            events = { event ->
                if (event is StreamEvent.Permission) {
                    asked = event
                    event.reply("once")
                }
            }
        )
        assertThat(reply.content).isEqualTo("approved")

        val permission = asked!!
        assertThat(permission.requestId).isEqualTo("per_1")
        assertThat(permission.action).isEqualTo("shell")
        assertThat(permission.title).isEqualTo("Allow shell command?")
        assertThat(permission.detail).isEqualTo("git push origin main")

        assertThat(server.takeRequest().path).isEqualTo("/api/session")
        assertThat(server.takeRequest().path).isEqualTo("/api/session/s3/prompt")
        assertThat(server.takeRequest().path).isEqualTo("/api/event")
        val answer = server.takeRequest()
        assertThat(answer.path).isEqualTo("/api/session/s3/permission/per_1/reply")
        assertThat(answer.body.readUtf8()).isEqualTo("""{"decision":"once"}""")
        assertThat(server.takeRequest().path).isEqualTo("/api/session/s3/message?order=asc")
    }

    @Test
    fun `listSessions reads the v2 envelope with auth`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"data":[
                {"id":"ses_1","title":"Fix login","agent":"build",
                 "model":{"id":"gpt-5","providerID":"openai"},
                 "time":{"created":1700000000000,"updated":1700000500000}},
                {"id":"ses_2","title":"Plan refactor","time":{"updated":1700000600000}}
            ],"cursor":{"next":"opaque"}}"""
        ))
        val sessions = gateway.listSessions(limit = 5)
        assertThat(sessions).hasSize(2)
        assertThat(sessions[0].id).isEqualTo("ses_1")
        assertThat(sessions[0].title).isEqualTo("Fix login")
        assertThat(sessions[0].agent).isEqualTo("build")
        assertThat(sessions[0].model).isEqualTo("openai/gpt-5")
        assertThat(sessions[0].updatedAt).isEqualTo(1700000500000)
        assertThat(sessions[1].id).isEqualTo("ses_2")
        assertThat(sessions[1].agent).isNull()
        assertThat(sessions[1].model).isNull()
        val request = server.takeRequest()
        assertThat(request.path).isEqualTo("/api/session?order=desc&limit=5")
        assertThat(request.getHeader("Authorization")).isEqualTo(
            "Basic " + java.util.Base64.getEncoder().encodeToString("opencode:test-key".toByteArray())
        )
    }

    @Test
    fun `session parser accepts the bare v1 array and refuses junk`() {
        val v1 = parseOpenCodeSessions(
            """[{"id":"ses_v1","title":"old server"},{"id":"ses_v1b"}]"""
        )
        assertThat(v1).hasSize(2)
        assertThat(v1[0].id).isEqualTo("ses_v1")
        assertThat(v1[0].title).isEqualTo("old server")
        assertThat(v1[1].title).isNull()
        assertThat(parseOpenCodeSessions("not json at all")).isEmpty()
        assertThat(parseOpenCodeSessions("""{"unexpected":"shape"}""")).isEmpty()
    }
}
