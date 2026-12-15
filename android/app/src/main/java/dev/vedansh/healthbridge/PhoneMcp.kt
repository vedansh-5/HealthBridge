package dev.vedansh.healthbridge

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

private val readOnly = ToolAnnotations(
    readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false,
)
private val requestServer = AttributeKey<Server>("requestServer")

private fun result(data: JsonObject) = CallToolResult(
    content = listOf(TextContent(data.toString())), structuredContent = data,
)

private fun invalidInput() = CallToolResult(
    content = listOf(TextContent("Choose a metric included in the shared report.")), isError = true,
)

// A session exposes a snapshot of exactly the chosen source, dates and metrics.
// The original question stays in the UI and never becomes a tool argument or result.
internal class PhoneMcp(private val report: Report) {
    val token: String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        ByteArray(32).also { SecureRandom().nextBytes(it) },
    )
    private val bearer = "Bearer $token".toByteArray()
    private val active = AtomicBoolean(false)
    private val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(ContentNegotiation) { json(McpJson) }
        intercept(ApplicationCallPipeline.Plugins) {
            val headers = call.request.headers
            val expectedHost = "127.0.0.1:${call.request.local.localPort}"
            val auth = headers[HttpHeaders.Authorization].orEmpty().toByteArray()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val denied = when {
                headers[HttpHeaders.Origin] != null || headers[HttpHeaders.Host] != expectedHost -> HttpStatusCode.Forbidden
                !active.get() || !MessageDigest.isEqual(auth, bearer) -> HttpStatusCode.Unauthorized
                headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { it > 32_768 } == true -> HttpStatusCode.PayloadTooLarge
                else -> null
            }
            if (denied != null) {
                if (denied == HttpStatusCode.Unauthorized) call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respond(denied)
                finish()
                return@intercept
            }
            try {
                proceed()
            } finally {
                withContext(NonCancellable) { call.attributes.getOrNull(requestServer)?.close() }
            }
        }
        mcpStatelessStreamableHttp {
            tools().also { call.attributes.put(requestServer, it) }
        }
    }

    suspend fun start(): String = withContext(Dispatchers.IO) {
        check(active.compareAndSet(false, true))
        try {
            engine.start(wait = false)
            val port = engine.engine.resolvedConnectors().single().port
            "http://127.0.0.1:$port/mcp"
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    suspend fun stop() {
        if (active.getAndSet(false)) {
            withContext(NonCancellable + Dispatchers.IO) { engine.stop(0, 1000) }
        }
    }

    private fun tools() = Server(
        Implementation("healthbridge", BuildConfig.VERSION_NAME),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
    ).apply {
        addTool(
            name = "list_metrics", title = "Available measurements",
            description = "List the metrics and date range in the report shared on this phone. Sleep uses the wake date.",
            toolAnnotations = readOnly,
        ) { request ->
            if (!request.arguments.isNullOrEmpty()) return@addTool invalidInput()
            result(buildJsonObject {
                put("source", reportSourceName(report.request.source))
                put("captured_at", report.days.first().getString("captured_at"))
                put("from", report.request.first.toString())
                put("through", report.request.span.last.toString())
                put("zone", report.request.zone.id)
                put("observed", JsonArray(report.observed.map(::JsonPrimitive)))
                put("no_records", JsonArray(report.empty.map(::JsonPrimitive)))
            })
        }
        val schema = ToolSchema(
            properties = buildJsonObject {
                put("metric", buildJsonObject {
                    put("type", "string")
                    put("description", "One observed metric key in this report.")
                    put("enum", JsonArray(report.observed.map(::JsonPrimitive)))
                })
            },
            required = listOf("metric"),
        )
        addTool(
            name = "read_daily_metric", title = "Read one daily series",
            description = "Read one measurement across the selected dates. Missing days carry an explicit status. Sleep stage durations are milliseconds.",
            inputSchema = schema, toolAnnotations = readOnly,
        ) { request ->
            val args = request.arguments
            val key = (args?.get("metric") as? JsonPrimitive)?.content
            if (args?.size != 1 || key == null || key !in report.observed) return@addTool invalidInput()
            result(buildJsonObject {
                put("source", reportSourceName(report.request.source))
                put("metric", key)
                metrics.getValue(key).unit.takeIf { it.isNotEmpty() }?.let { put("unit", it) }
                put("zone", report.request.zone.id)
                put("days", buildJsonArray {
                    report.days.forEach { row ->
                        val reading = row.getJSONObject("metrics").optJSONObject(key)
                        add(buildJsonObject {
                            put("day", row.getString("day"))
                            put("captured_at", row.getString("captured_at"))
                            put("status", if (reading == null) "no_records" else "observed")
                            if (reading != null) put("value", Json.parseToJsonElement(reading.toString()).jsonObject)
                        })
                    }
                })
            })
        }
        addTool(
            name = "get_report", title = "Read the shared report",
            description = "Read the reviewed report with daily measurements, coverage and the previous period if selected.",
            toolAnnotations = readOnly,
        ) { request ->
            if (!request.arguments.isNullOrEmpty()) return@addTool invalidInput()
            val text = report.text()
            CallToolResult(content = listOf(TextContent(text)), structuredContent = buildJsonObject { put("report", text) })
        }
    }
}
