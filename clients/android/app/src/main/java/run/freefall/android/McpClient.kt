package run.freefall.android

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit per-session MCP scope. Never reuse planner credentials. */
data class McpConfig(val url: String,val key: String,val allowed: Set<String>) {
    fun validation(): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return "Invalid MCP URL"
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.port > 65535) return "MCP requires HTTPS without URL credentials"
        if (allowed.isEmpty() || allowed.size > 30 || allowed.any { !it.matches(Regex("[A-Za-z0-9_.-]{1,128}")) }) return "Enter explicit MCP tool names"
        if (key.length > 4096 || key.any { it.code !in 33..126 }) return "Invalid MCP key"
        return null
    }
}

/** Streamable HTTP MCP. Network operations are serialized on one worker.
 * The upstream Rust Brain builds JSON-RPC requests, validates responses
 * and filters the catalog. No model can choose the endpoint or credentials.
 */
internal class McpClient(private val config: McpConfig, private val http: OkHttpClient) {
    private val worker = Executors.newSingleThreadExecutor()
    private val closed = AtomicBoolean(false)
    @Volatile private var inFlight: Call? = null
    private var nextId = 0L
    private var session: String? = null
    private var protocol = "2025-03-26"
    private var catalog: JSONArray? = null
    private val allowed = JSONArray(config.allowed.toList())

    private fun rpc(method: String,vararg fields: Pair<String,Any?>): JSONObject {
        check(!closed.get())
        val id = ++nextId
        val body = RustBrain.objectCall("op" to "mcp_request","method" to method,"id" to id,
            "allowed_tools" to allowed,*fields)
        val builder = Request.Builder().url(config.url).header("Accept","application/json, text/event-stream")
            .header("MCP-Protocol-Version",protocol).post(body.toString().toRequestBody("application/json".toMediaType()))
        session?.let { builder.header("Mcp-Session-Id",it) }
        if (config.key.isNotBlank()) builder.header("Authorization","Bearer ${config.key}")
        val c = http.newCall(builder.build())
        c.timeout().timeout(25,TimeUnit.SECONDS)
        inFlight = c
        try {
            check(!closed.get())
            c.execute().use { reply ->
                check(reply.isSuccessful) { "MCP HTTP ${reply.code}" }
                if (method == "initialize") reply.header("Mcp-Session-Id")?.let {
                    require(it.length in 1..512 && it.all { c -> c.code in 33..126 })
                    session = it
                }
                if (method == "notifications/initialized") return JSONObject()
                val source = reply.body?.source() ?: error("Missing MCP response")
                if (reply.header("Content-Type").orEmpty().startsWith("text/event-stream")) {
                    var total = 0
                    val event = StringBuilder()
                    while (!source.exhausted()) {
                        val line = source.readUtf8LineStrict(65536)
                        total += line.length+1
                        require(total <= 1_048_576)
                        event.append(line).append('\n')
                        if (line.isEmpty()) {
                            val data = event.lines().filter { it.startsWith("data:") }
                                .joinToString("\n") { it.removePrefix("data:").removePrefix(" ") }
                            val message = runCatching { JSONObject(data) }.getOrNull()
                            if (message?.optLong("id",-1L) == id)
                                return RustBrain.objectCall("op" to "mcp_http","id" to id,"raw" to event.toString())
                            event.setLength(0)
                        }
                    }
                    error("MCP response stream ended")
                }
                check(!source.request(1_048_577)) { "MCP response too large" }
                return RustBrain.objectCall("op" to "mcp_http","id" to id,"raw" to source.readUtf8())
            }
        } finally { inFlight = null }
    }

    private fun list(): JSONArray {
        catalog?.let { return it }
        val init = rpc("initialize","protocol_version" to protocol)
        val chosen = init.getString("protocolVersion")
        require(chosen in setOf("2025-03-26","2025-06-18","2025-11-25")) { "Unsupported MCP version" }
        protocol = chosen
        rpc("notifications/initialized")
        val tools = JSONArray()
        var cursor: String? = null
        repeat(5) {
            val result = rpc("tools/list","cursor" to cursor)
            val page = result.getJSONArray("tools")
            for (i in 0 until minOf(page.length(),100)) tools.put(page.getJSONObject(i))
            cursor = result.optString("nextCursor","").ifBlank { null }
            if (cursor == null) {
                val filtered = RustBrain.call("op" to "mcp_catalog","allowed_tools" to allowed,"tools" to tools) as JSONArray
                catalog = filtered
                return filtered
            }
        }
        error("MCP catalog exceeds page limit")
    }

    fun discover(result: (Result<JSONArray>) -> Unit) {
        if (closed.get()) return
        worker.execute { val value = runCatching { list() }; if (!closed.get()) result(value) }
    }
    fun call(tool: JSONObject,result: (Result<String>) -> Unit) {
        if (closed.get()) return
        worker.execute {
            val value = runCatching {
                val name = tool.getString("name")
                check(name in config.allowed)
                val available = list()
                check((0 until available.length()).any { available.getJSONObject(it).getString("name") == name })
                rpc("tools/call","name" to name,"arguments" to tool.getJSONObject("arguments")).toString().take(900)
            }
            if (!closed.get()) result(value)
        }
    }
    fun cancelPending() { inFlight?.cancel() }
    fun close() { closed.set(true); cancelPending(); worker.shutdownNow() }
}
