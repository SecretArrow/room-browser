package com.roombrowser.agent

import com.roombrowser.domain.agent.AgentClientIdentity
import com.roombrowser.domain.agent.AgentGateway
import com.roombrowser.domain.agent.AgentHttpException
import com.roombrowser.domain.agent.AgentJson
import com.roombrowser.domain.agent.AgentUsage
import com.roombrowser.domain.agent.AgentVisionSupport
import com.roombrowser.domain.agent.ChatMessage
import com.roombrowser.domain.agent.ChatRequest
import com.roombrowser.domain.agent.ModelListParser
import com.roombrowser.domain.agent.OpenCodeModelsParser
import com.roombrowser.domain.agent.OpenCodeToolCallParser
import com.roombrowser.domain.agent.OpenCodeWire
import com.roombrowser.domain.agent.StreamEvent
import com.roombrowser.domain.agent.ToolDef
import com.roombrowser.domain.agent.TurnUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Agent transport for an **opencode serve** backend (protocol "OPENCODE").
 *
 * opencode's server API is session-based and NOT OpenAI-compatible, so this
 * gateway bridges both directions while keeping [AgentLoop] untouched:
 *
 *  - Outbound: only the messages not yet sent are posted (delta) as ONE
 *    prompt text (system → labelled text, tool results → "TOOL RESULT"
 *    labels). The server-side session keeps the context, so nothing is ever
 *    re-sent. The model is instructed (first message of the session) to emit
 *    browser tool calls as JSON blocks because opencode has no native
 *    browser tools; parsed calls become real [ChatMessage.toolCalls].
 *
 *  - Auth: HTTP Basic, fixed username `opencode`, password = the server
 *    password (`OPENCODE_PASSWORD` on the host). The apiKey field of the
 *    provider carries that password.
 *
 *  - Transport (v2 API, `opencode serve` current): `POST /api/session` to
 *    create, `POST /api/session/{id}/prompt` to queue the turn (it returns
 *    once queued, not when finished), then the GLOBAL SSE stream
 *    `GET /api/event` is followed — `session.text.delta` / `session.reasoning.delta`
 *    stream live, `session.execution.succeeded|failed|interrupted` ends the
 *    turn — and the transcript settles from `GET /api/session/{id}/message`.
 *    Cancelling the turn calls `POST /api/session/{id}/interrupt`, so Stop
 *    actually stops the server-side agent.
 *
 *  - Fallback (v1 servers, older `opencode serve`): `POST /session/{id}/message`
 *    + polling `GET /session/{id}/message` — the pre-v2 flow, selected
 *    automatically when the v2 routes answer 404.
 *
 * A turn that was trimmed by the loop (history shrank) transparently starts
 * a fresh opencode session and replays the visible history.
 *
 * Screenshots are NOT supported — the bridge carries text only, so
 * [AgentVisionSupport] reports OPENCODE as unable and the caller must refuse
 * before a request is built.
 */
class OpenCodeAgentGateway(
    client: OkHttpClient,
    baseUrl: String,
    private val apiKey: String,
    /**
     * The opencode AGENT the session runs as — opencode's built-ins are
     * `build` (full edit/run agent), `plan` (read-only planning) and
     * `general` (subagent-style research). Sent on session creation and
     * switched onto a resumed one; null keeps whatever the server defaults to.
     */
    private val agent: String? = null,
    /**
     * A SERVER-side session id to continue instead of creating a new one —
     * the sessions list ([listSessions]) hands these out. On the first turn
     * the gateway adopts the id, never sends the tool-protocol intro (the
     * server session already carries its own context) and posts ONLY the
     * newest conversation message, so a resumed session receives the user's
     * next words rather than a replay of a history it already holds.
     */
    private val resumeSessionId: String? = null,
    pollIntervalMs: Long = POLL_INTERVAL_MS,
    pollTotalMs: Long = POLL_TOTAL_MS
) : AgentGateway {

    private val pollInterval = pollIntervalMs
    private val pollTotal = pollTotalMs

    private val callFactory: OkHttpClient = client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS) // per-read (heartbeats keep SSE alive)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val base: String = baseUrl.trim().trimEnd('/')

    init {
        require(base.startsWith("http://") || base.startsWith("https://")) {
            "OpenCode base URL must start with http:// or https://"
        }
    }

    // Session state (one gateway instance == one agent turn == one session)
    private var sessionId: String? = null
    private var sentCount = 0
    private var introSent = false
    private val consumedIds = mutableSetOf<String>()

    /**
     * A permission the server asked and nobody has answered yet. While it
     * stands the SSE follow-outlives its deadline — the server will not run
     * the step until it is answered, so a person reading a shell command on
     * their phone must not be raced by a four-minute stream timeout. Cleared
     * by `permission.replied` (and by answering).
     */
    @Volatile
    private var permissionPending = false

    /** Set once [resumeSessionId] has been adopted by [chat]. */
    private var resumeAdopted = false

    // null = not probed yet; true = v2 API; false = v1 fallback.
    private var serverV2: Boolean? = null
    private var lastModel: String? = null

    // ------------------------------------------------------------------ chat

    override suspend fun chat(
        request: ChatRequest,
        events: suspend (StreamEvent) -> Unit
    ): ChatMessage = withContext(Dispatchers.IO) {
        val messages = request.messages

        // History was trimmed (or this is a fresh turn) → replay from scratch.
        if (sentCount > messages.size) {
            sessionId = null
            sentCount = 0
            introSent = false
            consumedIds.clear()
        }

        // A resumed server session is adopted once, on the first call: the id
        // becomes the session, the intro is skipped (the server side already
        // runs its own agent with its own system prompt) and the send offset
        // parks at "everything except the newest message" — the newest is the
        // only text the server session has never seen. Every later call in
        // this turn flows through the ordinary delta machinery from there.
        if (resumeSessionId != null && !resumeAdopted) {
            resumeAdopted = true
            sessionId = resumeSessionId
            // v2-ness is unknown for an adopted id; the prompt route's 404
            // handler below downgrades to v1 exactly as a fresh probe would.
            serverV2 = null
            introSent = true
            sentCount = (messages.size - 1).coerceAtLeast(0)
        }

        val sid = ensureSession()
        maybeSwitchModel(sid, request.model)
        if (resumeAdopted && agent != null) maybeSwitchAgent(sid)
        val delta = messages.drop(sentCount)
        val outgoing = buildOutgoing(delta, request.tools)

        try {
            sendPrompt(sid, outgoing, request.model)
            sentCount = messages.size

            val rawText = awaitReply(sid, events)
            val parsed = OpenCodeToolCallParser.parse(rawText, enabled = request.tools != null)
            ChatMessage(
                role = "assistant",
                content = parsed.text.ifBlank { rawText.take(200) }.ifBlank { null },
                toolCalls = parsed.toolCalls.takeIf { it.isNotEmpty() }
            )
        } catch (e: CancellationException) {
            // The user pressed Stop: tell the server to drop the run too,
            // otherwise the PC-side agent keeps burning tokens.
            runCatching { interrupt(sid) }
            throw e
        }
    }

    /**
     * Builds the single outgoing text: the text-tool protocol briefing on
     * the first message of a session + the labelled conversation delta.
     */
    private fun buildOutgoing(delta: List<ChatMessage>, tools: List<ToolDef>?): String {
        val sb = StringBuilder()
        if (!introSent) {
            introSent = true
            sb.append(intro(tools))
            sb.append("\n\n---\n\n")
        }
        sb.append(delta.joinToString("\n\n---\n\n") { render(it) })
        return sb.toString().ifBlank { "(continue)" }
    }

    private fun render(message: ChatMessage): String = when (message.role) {
        "system" -> "SYSTEM:\n${message.content.orEmpty()}"
        "assistant" -> "ASSISTANT:\n${message.content.orEmpty()}"
        "tool" -> "TOOL RESULT (${message.toolCallId.orEmpty()}):\n${message.content.orEmpty()}"
        else -> message.content.orEmpty()
    }

    private fun intro(tools: List<ToolDef>?): String {
        val catalogue = if (tools.isNullOrEmpty()) {
            "(No browser tools are available for this reply — answer in plain text.)"
        } else {
            AgentJson.encodeToString(ListSerializer(ToolDef.serializer()), tools)
        }
        return """
            |You are driving an Android web browser (Room Browser) through a TEXT-BASED tool-call protocol:
            |this backend has no native tool calling, so you request actions by replying with ONE fenced JSON block:
            |
            |```json
            |{"tool_calls":[{"function":{"name":"<tool_name>","arguments":{...}}}]}
            |```
            |
            |Rules:
            |1. The available browser tools (name, description, JSON argument schema) are listed below.
            |2. Batch several tool calls in the same block only when they are independent.
            |3. After each block you will receive "TOOL RESULT (...)" messages — read them, then continue.
            |4. When the task is finished (or you only need to talk), reply with plain text and NO JSON block.
            |5. Never fabricate tool results; wait for them.
            |
            |TOOLS:
            |$catalogue
        """.trimMargin()
    }

    // ---------------------------------------------------------------- reply

    /**
     * Waits for the assistant reply: v2 follows the global SSE event stream
     * (live deltas, execution end as the completion signal) and then settles
     * the final text/usage from the transcript endpoint; v1 (or an SSE
     * connection that fails outright) falls back to transcript polling.
     */
    private suspend fun awaitReply(
        sid: String,
        events: suspend (StreamEvent) -> Unit
    ): String = withContext(Dispatchers.IO) {
        if (serverV2 == false) return@withContext awaitAssistant(sid, events)

        val streamed = StringBuilder()
        val sseWorked = runCatching { followEventStream(sid, events, streamed) }.getOrDefault(false)
        if (!sseWorked && streamed.isEmpty()) {
            // v2 without a usable event stream (proxy strips SSE etc.) —
            // the polling path reads the same transcript endpoint.
            return@withContext awaitAssistant(sid, events)
        }

        // Settle from the transcript: authoritative text + usage + consume.
        val final = fetchMessages(sid)
            .filter { it.role == "assistant" && it.text.isNotBlank() && (it.id == null || it.id !in consumedIds) }
            .lastOrNull()
        if (final != null) {
            final.id?.let { consumedIds.add(it) }
            final.usage?.let { events(StreamEvent.Usage(it.promptTokens, it.completionTokens)) }
        }
        val text = final?.text?.ifBlank { null } ?: streamed.toString()
        text.ifBlank {
            throw AgentHttpException(-1, "opencode did not produce an assistant reply within ${pollTotal / 1000}s")
        }
    }

    /**
     * Reads `GET /api/event` (the one global SSE stream) until the session's
     * execution ends. Deltas are forwarded live; returns true when the
     * stream connected and was followed (even to EOF), false when the
     * connection itself failed — callers then use the polling path.
     */
    private suspend fun followEventStream(
        sid: String,
        events: suspend (StreamEvent) -> Unit,
        streamed: StringBuilder
    ): Boolean {
        val builder = Request.Builder()
            .url("$base/api/event")
            .get()
            .header("Accept", "text/event-stream")
            .header("User-Agent", AgentClientIdentity.userAgent(base))
        authHeader()?.let { builder.header("Authorization", it) }

        val response = execute(builder.build())
        try {
            if (!response.isSuccessful) return false
            val source = response.body?.byteStream()?.buffered() ?: return false
            val deadline = System.currentTimeMillis() + pollTotal
            // A pending permission holds the stream open past the deadline:
            // the server parks the run until it is answered, so the only way
            // the turn can move is the answer the person is typing right now.
            while (System.currentTimeMillis() < deadline || permissionPending) {
                if (!currentCoroutineContext().isActive) throw CancellationException("opencode event stream cancelled")
                val line = runCatching { source.readLn() }.getOrNull() ?: break // EOF
                if (!line.startsWith("data:")) continue // heartbeats/comments/blanks
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                val event = runCatching {
                    AgentJson.parseToJsonElement(payload) as? JsonObject
                }.getOrNull() ?: continue
                handleEvent(event, sid, events, streamed)?.let { done -> if (done) return true }
            }
            return true // EOF/deadline — settle from the transcript
        } finally {
            runCatching { response.close() }
        }
    }

    /** Returns true when this event means "the session's turn ended". */
    private suspend fun handleEvent(
        event: JsonObject,
        sid: String,
        events: suspend (StreamEvent) -> Unit,
        streamed: StringBuilder
    ): Boolean {
        val data = event["data"] as? JsonObject ?: return false
        // sessionID lives in data on execution events, on the durable
        // envelope's aggregateID for persisted ones — and is simply ABSENT on
        // bare deltas (they belong to whatever session is streaming). Absent
        // on this single-session connection means "ours"; a mismatched
        // explicit id means another session's event and is dropped.
        val ref = (data["sessionID"] as? JsonPrimitive)?.contentOrNull
            ?: (event["durable"] as? JsonObject)
                ?.get("aggregateID")?.let { (it as? JsonPrimitive)?.contentOrNull }
        if (ref != null && ref != sid) return false
        when ((event["type"] as? JsonPrimitive)?.contentOrNull) {
            "session.text.delta" -> {
                val delta = (data["delta"] as? JsonPrimitive)?.contentOrNull ?: return false
                if (delta.isNotEmpty()) {
                    streamed.append(delta)
                    events(StreamEvent.Text(delta))
                }
            }
            "session.reasoning.delta" -> {
                val delta = (data["delta"] as? JsonPrimitive)?.contentOrNull ?: return false
                if (delta.isNotEmpty()) events(StreamEvent.Thinking(delta))
            }
            "permission.asked" -> {
                // The server-side agent wants an approval. Everything the
                // request carries is surfaced verbatim — the action word and
                // the resources are what a person needs to judge a shell
                // command — and the reply lambda closes over THIS gateway's
                // session and request id, so the answer is one call.
                val id = (data["id"] as? JsonPrimitive)?.contentOrNull ?: return false
                val action = (data["action"] as? JsonPrimitive)?.contentOrNull ?: "permission"
                val message = (data["message"] as? JsonPrimitive)?.contentOrNull
                val resources = (data["resources"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                permissionPending = true
                events(
                    StreamEvent.Permission(
                        requestId = id,
                        action = action,
                        title = message ?: if (resources.isEmpty()) action else "$action: ${resources.first()}",
                        detail = resources.joinToString("\n").ifBlank { message ?: action },
                        reply = { decision ->
                            respondPermission(sid, id, decision)
                            permissionPending = false
                        }
                    )
                )
            }
            "permission.replied" -> permissionPending = false
            "session.execution.succeeded", "session.execution.failed",
            "session.execution.interrupted", "session.idle" -> return true
        }
        return false
    }

    /** Single line read that treats CR as part of the terminator. */
    private fun java.io.InputStream.readLn(): String {
        val sb = StringBuilder()
        while (true) {
            val b = read()
            if (b == -1) { if (sb.isEmpty()) return ""; break }
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- poll (v1 / SSE-less fallback)

    private class OpMessage(
        val id: String?,
        val role: String,
        val text: String,
        /** The message's reported token counts, null when the server attached none. */
        val usage: TurnUsage? = null
    )

    /**
     * Polls the transcript endpoint until a NEW assistant message appears
     * (id not yet consumed) and stabilizes; emits text deltas for streaming.
     */
    private suspend fun awaitAssistant(
        sid: String,
        events: suspend (StreamEvent) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + pollTotal
        var streamedId: String? = null
        var streamedLen = 0
        var stablePolls = 0
        var lastText = ""

        // The one exit for a COMPLETED assistant message: its token report —
        // when the server attached one — is emitted exactly where the text is
        // declared final, so the count belongs to the message it describes.
        // A deadline exit emits nothing: the message never finished.
        suspend fun complete(message: OpMessage): String {
            message.usage?.let { events(StreamEvent.Usage(it.promptTokens, it.completionTokens)) }
            return message.text
        }

        while (System.currentTimeMillis() < deadline) {
            if (!currentCoroutineContext().isActive) throw CancellationException("opencode poll cancelled")
            val messages = fetchMessages(sid)
            val target = messages
                .filter { it.role == "assistant" && it.text.isNotBlank() && (it.id == null || it.id !in consumedIds) }
                .lastOrNull()

            if (target != null) {
                if (target.id != null && target.id != streamedId) {
                    // A different (newer) assistant message replaced the old one.
                    streamedId = target.id
                    streamedLen = 0
                }
                if (target.text.length > streamedLen) {
                    val deltaText = target.text.substring(streamedLen)
                    events(StreamEvent.Text(deltaText))
                    streamedLen = target.text.length
                    stablePolls = 0
                }
                lastText = target.text

                // Completion heuristics: a parseable tool block, or the text
                // stopped growing for two consecutive polls.
                val hasToolBlock = target.text.contains("\"tool_calls\"") ||
                    target.text.contains("\"actions\"") ||
                    target.text.contains("\"tool_call\"") ||
                    target.text.contains("```")
                if (hasToolBlock && OpenCodeToolCallParser.parse(target.text, enabled = true).toolCalls.isNotEmpty()) {
                    target.id?.let { consumedIds.add(it) }
                    return@withContext complete(target)
                }
                stablePolls++
                if (stablePolls >= 2) {
                    target.id?.let { consumedIds.add(it) }
                    return@withContext complete(target)
                }
            } else {
                stablePolls = 0
            }
            delay(pollInterval)
        }
        // Deadline reached — return whatever streamed (may be blank).
        lastText.ifBlank { throw AgentHttpException(-1, "opencode did not produce an assistant reply within ${pollTotal / 1000}s") }
    }

    private fun transcriptPath(sid: String): String =
        if (serverV2 == true) "$base/api/session/$sid/message?order=asc" else "$base/session/$sid/message"

    private suspend fun fetchMessages(sid: String): List<OpMessage> {
        val builder = Request.Builder()
            .url(transcriptPath(sid))
            .get()
            .header("Accept", "application/json")
        authHeader()?.let { builder.header("Authorization", it) }
        val response = execute(builder.build())
        try {
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) throw AgentHttpException(response.code, text.take(500))
            return parseMessages(text)
        } finally {
            runCatching { response.close() }
        }
    }

    /**
     * Lenient parser for BOTH generations: bare array, {items:[…]},
     * {messages:[…]}, {data:[…]}; per item v1 `role`+`parts`, v2
     * `type`+`content` — the part shape `{"type":"text","text":…}` is
     * identical in both, so one extractor covers both eras.
     */
    private fun parseMessages(body: String): List<OpMessage> = runCatching {
        val root = AgentJson.parseToJsonElement(body.trim())
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> root["items"] as? JsonArray
                ?: root["messages"] as? JsonArray
                ?: root["data"] as? JsonArray
            else -> null
        } ?: return emptyList()
        items.mapNotNull { el ->
            val wrapper = el as? JsonObject ?: return@mapNotNull null
            val msg = wrapper["message"] as? JsonObject ?: wrapper
            val role = (msg["role"] as? JsonPrimitive)?.contentOrNull
                ?: (msg["type"] as? JsonPrimitive)?.contentOrNull
                ?: return@mapNotNull null
            val id = (msg["id"] as? JsonPrimitive)?.contentOrNull
                ?: (wrapper["id"] as? JsonPrimitive)?.contentOrNull
            val parts = msg["parts"] as? JsonArray ?: msg["content"] as? JsonArray
            val text = parts.orEmpty().mapNotNull { p ->
                val po = p as? JsonObject ?: return@mapNotNull null
                if ((po["type"] as? JsonPrimitive)?.contentOrNull == "text") {
                    (po["text"] as? JsonPrimitive)?.contentOrNull
                } else null
            }.joinToString("")
            // opencode reports per-message token counts on the message info
            // ("tokens": {"input": …, "output": …}); shapes without them read
            // as null, and a null pair yields no usage at all — the count is
            // taken from the wire or not taken, never invented.
            val tokens = msg["tokens"] as? JsonObject
            OpMessage(
                id,
                role,
                text,
                AgentUsage.of(
                    (tokens?.get("input") as? JsonPrimitive)?.intOrNull,
                    (tokens?.get("output") as? JsonPrimitive)?.intOrNull
                )
            )
        }
    }.getOrDefault(emptyList())

    // ---------------------------------------------------------------- session & send

    /** Fixed Basic username required by every opencode server build. */
    private fun authHeader(): String? {
        if (apiKey.isBlank()) return null
        val raw = Base64.getEncoder().encodeToString("opencode:$apiKey".toByteArray())
        return "Basic $raw"
    }

    private fun jsonBody(json: String) = json.toRequestBody("application/json; charset=utf-8".toMediaType())

    private suspend fun ensureSession(): String {
        sessionId?.let { return it }

        // v2 first: POST /api/session {"title": …} → {data:{id}} or {id}.
        // A 404 means "older server without the /api routes" and falls
        // through to the v1 chain below; anything else either returns a
        // session id or throws the real error right here.
        val post = Request.Builder()
            .url("$base/api/session")
            .post(
                jsonBody(
                    buildJsonObject {
                        put("title", "Room Browser Agent")
                        // The session's agent is set at creation; a resumed
                        // session is switched by [maybeSwitchAgent] instead.
                        agent?.let { put("agent", it) }
                    }.toString()
                )
            )
            .header("Accept", "application/json")
            .header("User-Agent", AgentClientIdentity.userAgent(base))
        authHeader()?.let { post.header("Authorization", it) }
        val v2Response = execute(post.build())
        try {
            if (v2Response.code != 404) {
                if (!v2Response.isSuccessful) throw AgentHttpException(v2Response.code, errorBody(v2Response))
                val text = v2Response.body?.string() ?: ""
                val root = runCatching { AgentJson.parseToJsonElement(text.trim()) as? JsonObject }.getOrNull()
                val id = root?.let { obj ->
                    (obj["id"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["data"] as? JsonObject)?.let { (it["id"] as? JsonPrimitive)?.contentOrNull }
                } ?: throw AgentHttpException(-1, "opencode returned a session without an id")
                serverV2 = true
                sessionId = id
                return id
            }
        } finally {
            runCatching { v2Response.close() }
        }
        // v1 fallback: POST /session.
        serverV2 = false
        val body = OpenCodeWire.createSessionBody("Room Browser Agent")
        val builder = Request.Builder()
            .url("$base/session")
            .post(jsonBody(body))
            .header("Accept", "application/json")
            .header("User-Agent", AgentClientIdentity.userAgent(base))
        authHeader()?.let { builder.header("Authorization", it) }
        val response = execute(builder.build())
        try {
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) throw AgentHttpException(response.code, text.take(500))
            val root = runCatching {
                AgentJson.parseToJsonElement(text.trim()) as? JsonObject
            }.getOrNull()
            val id = root?.let { obj ->
                (obj["id"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["info"] as? JsonObject)?.let { (it["id"] as? JsonPrimitive)?.contentOrNull }
            } ?: throw AgentHttpException(-1, "opencode returned a session without an id")
            sessionId = id
            return id
        } finally {
            runCatching { response.close() }
        }
    }

    /**
     * v2: `POST /api/session/:id/prompt` (returns once QUEUED — streaming is
     * the event stream's job). 404 → v1: `POST /session/:id/message`.
     */
    private suspend fun sendPrompt(sid: String, text: String, model: String?) {
        if (serverV2 != false) {
            // Manual JSON escaping — the text is a JSON string payload.
            val bodyText = text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
            val post = Request.Builder()
                .url("$base/api/session/$sid/prompt")
                .post(jsonBody("{\"text\":\"$bodyText\"}"))
                .header("Accept", "application/json")
                .header("User-Agent", AgentClientIdentity.userAgent(base))
            authHeader()?.let { post.header("Authorization", it) }
            val response = execute(post.build())
            try {
                if (response.code == 404) {
                    serverV2 = false
                } else if (!response.isSuccessful) {
                    throw AgentHttpException(response.code, errorBody(response))
                } else {
                    serverV2 = true
                    return
                }
            } finally {
                runCatching { response.close() }
            }
        }

        // v1 path (or a v2 server that lost the route): the classic message post.
        val body = OpenCodeWire.messageBody(model ?: "", text)
        val post = Request.Builder()
            .url("$base/session/$sid/message")
            .post(jsonBody(body))
            .header("Accept", "application/json")
            .header("User-Agent", AgentClientIdentity.userAgent(base))
        authHeader()?.let { post.header("Authorization", it) }
        val response = execute(post.build())
        try {
            if (!response.isSuccessful) throw AgentHttpException(response.code, errorBody(response))
        } finally {
            runCatching { response.close() }
        }
    }

    /** Best-effort per-session model switch (v2 only): ignored on failure. */
    private suspend fun maybeSwitchModel(sid: String, model: String?) {
        if (serverV2 != true || model.isNullOrBlank() || !model.contains("/")) return
        if (model == lastModel) return
        lastModel = model
        runCatching {
            val providerID = model.substringBefore('/')
            val modelID = model.substringAfter('/')
            val post = Request.Builder()
                .url("$base/api/session/$sid/model")
                .post(jsonBody("""{"model":{"id":"$modelID","providerID":"$providerID"}}"""))
                .header("Accept", "application/json")
            authHeader()?.let { post.header("Authorization", it) }
            val response = execute(post.build())
            runCatching { response.close() }
        }
    }

    /** v2 `POST /api/session/:id/interrupt`; v1 servers get `POST …/abort`. */
    private suspend fun interrupt(sid: String) {
        val path = if (serverV2 != false) "/api/session/$sid/interrupt" else "/session/$sid/abort"
        val post = Request.Builder()
            .url("$base$path")
            .post(jsonBody("{}"))
            .header("Accept", "application/json")
        authHeader()?.let { post.header("Authorization", it) }
        val response = execute(post.build())
        runCatching { response.close() }
    }

    /**
     * Best-effort agent switch on a RESUMED session (v2 only): a session
     * created fresh already carries [agent] in its create body, so only an
     * adopted one needs the switch. Ignored on failure — the turn proceeds
     * with whatever agent the server session was running.
     */
    private suspend fun maybeSwitchAgent(sid: String) {
        if (serverV2 == false || agent.isNullOrBlank()) return
        runCatching {
            val post = Request.Builder()
                .url("$base/api/session/$sid/agent")
                .post(jsonBody(buildJsonObject { put("agent", agent) }.toString()))
                .header("Accept", "application/json")
                .header("User-Agent", AgentClientIdentity.userAgent(base))
            authHeader()?.let { post.header("Authorization", it) }
            val response = execute(post.build())
            runCatching { response.close() }
        }
    }

    // ------------------------------------------------------------ permissions

    /**
     * Answers a server-side permission request — the phone's half of
     * opencode's `permission.asked` round-trip. [decision] is the server's
     * vocabulary: `"once"` (this ask), `"always"` (save the proposed patterns)
     * or `"reject"` (this one and every other pending ask in the session).
     * Returns whether the server accepted the reply; a v1 server has no
     * permission round-trip, so there the answer is always false.
     */
    suspend fun respondPermission(
        sessionId: String,
        requestId: String,
        decision: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (serverV2 == false) return@withContext false
        runCatching {
            val post = Request.Builder()
                .url("$base/api/session/$sessionId/permission/$requestId/reply")
                .post(jsonBody(buildJsonObject { put("decision", decision) }.toString()))
                .header("Accept", "application/json")
                .header("User-Agent", AgentClientIdentity.userAgent(base))
            authHeader()?.let { post.header("Authorization", it) }
            val response = execute(post.build())
            try {
                response.isSuccessful
            } finally {
                runCatching { response.close() }
            }
        }.getOrDefault(false)
    }

    // --------------------------------------------------------------- sessions

    /**
     * The server's own sessions, newest first — the list the "continue a
     * server session" picker is built from. v2 reads `GET /api/session`
     * (`{data:[Session.Info]}`); a v1 server's `GET /session` returns a bare
     * array, and the parser accepts both spellings.
     */
    suspend fun listSessions(limit: Int = 30): List<OpServerSession> = withContext(Dispatchers.IO) {
        val url = if (serverV2 == false) "$base/session" else "$base/api/session?order=desc&limit=$limit"
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("User-Agent", AgentClientIdentity.userAgent(base))
        authHeader()?.let { builder.header("Authorization", it) }
        val response = execute(builder.build())
        try {
            if (!response.isSuccessful) throw AgentHttpException(response.code, errorBody(response))
            parseOpenCodeSessions(response.body?.string() ?: "")
        } finally {
            runCatching { response.close() }
        }
    }

    // ---------------------------------------------------------------- models

    override suspend fun listModels(): List<String> {
        // v2: GET /api/model → {data:[Model.Info]} with providerID/modelID.
        runCatching {
            val builder = Request.Builder()
                .url("$base/api/model")
                .get()
                .header("Accept", "application/json")
            authHeader()?.let { builder.header("Authorization", it) }
            val response = execute(builder.build())
            try {
                if (!response.isSuccessful) return@runCatching
                val models = parseModelsV2(response.body?.string() ?: "")
                if (models.isNotEmpty()) {
                    serverV2 = true
                    return models
                }
            } finally {
                runCatching { response.close() }
            }
        }
        // v1 chain.
        for (endpoint in listOf("/provider", "/config/providers")) {
            val builder = Request.Builder()
                .url("$base$endpoint")
                .get()
                .header("Accept", "application/json")
            authHeader()?.let { builder.header("Authorization", it) }
            val response = execute(builder.build())
            try {
                val text = response.body?.string() ?: ""
                if (!response.isSuccessful) continue
                val models = OpenCodeModelsParser.parse(text)
                if (models.isNotEmpty()) return models
            } finally {
                runCatching { response.close() }
            }
        }
        // Last resort: some setups proxy an OpenAI-style /models too.
        val builder = Request.Builder()
            .url("$base/models")
            .get()
            .header("Accept", "application/json")
        authHeader()?.let { builder.header("Authorization", it) }
        val response = execute(builder.build())
        try {
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) throw AgentHttpException(response.code, text.take(500))
            val models = ModelListParser.parse(text)
            if (models.isEmpty()) {
                throw AgentHttpException(
                    response.code,
                    "opencode returned no models at /api/model — is `opencode serve` running and reachable?"
                )
            }
            return models
        } finally {
            runCatching { response.close() }
        }
    }

    private fun parseModelsV2(body: String): List<String> = runCatching {
        val root = AgentJson.parseToJsonElement(body.trim())
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> root["data"] as? JsonArray
            else -> null
        } ?: return emptyList()
        items.mapNotNull { el ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val providerID = (m["providerID"] as? JsonPrimitive)?.contentOrNull
            val modelID = (m["modelID"] as? JsonPrimitive)?.contentOrNull
            if (!providerID.isNullOrEmpty() && !modelID.isNullOrEmpty()) {
                "$providerID/$modelID"
            } else {
                (m["id"] as? JsonPrimitive)?.contentOrNull
            }
        }.filterNotNull().filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    // ---------------------------------------------------------------- utils

    private fun errorBody(response: Response): String = runCatching {
        response.body?.string()?.take(500) ?: ""
    }.getOrDefault("")

    private suspend fun execute(request: Request): Response =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call: Call = callFactory.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    if (continuation.isActive) {
                        if (call.isCanceled()) {
                            continuation.resumeWithException(CancellationException("opencode request cancelled"))
                        } else {
                            continuation.resumeWithException(
                                AgentHttpException(-1, "connection failed: ${e.message ?: e.javaClass.simpleName}")
                            )
                        }
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) continuation.resume(response)
                    else response.close()
                }
            })
        }

    companion object {
        const val POLL_INTERVAL_MS = 1500L
        const val POLL_TOTAL_MS = 240_000L
    }
}

/**
 * One server-side opencode session, as [OpenCodeAgentGateway.listSessions]
 * hands it to the "continue a server session" picker. [title]/[agent]/[model]
 * are whatever the server recorded (any may be missing); [updatedAt] is the
 * session's last activity in epoch millis, or null when the server said none.
 */
data class OpServerSession(
    val id: String,
    val title: String?,
    val updatedAt: Long?,
    val agent: String?,
    val model: String?
)

/**
 * Parses a session listing that may arrive in either spelling: v2's
 * `{"data":[Session.Info], "cursor":…}` envelope or v1's bare array. Unknown
 * shapes read as an empty list — a picker that shows nothing is honest, a
 * picker that crashes is not.
 */
internal fun parseOpenCodeSessions(text: String): List<OpServerSession> {
    val root = runCatching { AgentJson.parseToJsonElement(text.trim()) }.getOrNull() ?: return emptyList()
    // v2 wraps in {"data":[…]}; v1 answers a bare array. Anything else — an
    // error object, a primitive, prose — reads as "no sessions".
    val items = when (root) {
        is JsonArray -> root
        is JsonObject -> root["data"] as? JsonArray
        else -> null
    } ?: return emptyList()
    return items.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val time = obj["time"] as? JsonObject
        OpServerSession(
            id = id,
            title = (obj["title"] as? JsonPrimitive)?.contentOrNull,
            updatedAt = (time?.get("updated") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                ?: (time?.get("created") as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
            agent = (obj["agent"] as? JsonPrimitive)?.contentOrNull,
            model = (obj["model"] as? JsonObject)?.let { m ->
                (m["id"] as? JsonPrimitive)?.contentOrNull
                    ?.let { id ->
                        (m["providerID"] as? JsonPrimitive)?.contentOrNull?.let { p -> "$p/$id" } ?: id
                    }
            }
        )
    }
}
