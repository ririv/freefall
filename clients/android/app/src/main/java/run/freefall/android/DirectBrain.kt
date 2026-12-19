package run.freefall.android

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

class DirectConfig(val base: String, val key: String, val model: String, val sttModel: String, val speak: Boolean, val decider: DeciderConfig? = null, val mcp: McpConfig? = null,
                   val streaming: Boolean = true, val realtimeModel: String = "") {
    fun validation(): String? {
        val uri = try { URI(base) } catch (_: Exception) { return "Invalid model Base URL" }
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.port > 65535) return "Model API requires HTTPS without credentials in the URL"
        if (key.isBlank() || key.length > 4096 || key.any { it.code !in 33..126 }) return "Enter a valid API key"
        if (model.isBlank() || model.length > 200 || sttModel.length > 200) return "Enter a model ID"
        if (realtimeModel.length > 200) return "Invalid realtime model ID"
        return decider?.validation() ?: mcp?.validation()
    }
}

object Wave {
    fun pcm16(pcm: ByteArray): ByteArray = requireNotNull(NativeCore.wav(pcm)) { "Invalid PCM" }
}

data class PlanStep(val line: String, val risky: Boolean, val tool: JSONObject? = null)

/** One observed action per turn. The service, not a model response, owns all input. */
class DirectBrain(private val config: DirectConfig, private val http: OkHttpClient) {
    private val closed = AtomicBoolean(false)
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private val mcp = config.mcp?.let { McpClient(it,http) }
    val realtimeEnabled: Boolean get() = config.realtimeModel.isNotBlank()
    internal fun liveSpeech() = LiveSpeech(config,http)
    val realtimeSpeak: Boolean get() = realtimeEnabled && config.speak
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    val hasDecider: Boolean get() = config.decider != null
    private val jsonType = "application/json".toMediaType()
    private fun request(path: String, body: RequestBody, base: String = config.base, key: String = config.key,
                        decision: Boolean = false, callback: (Result<String>) -> Unit) {
        if (closed.get()) return
        val req = try { Request.Builder().url(base.trimEnd('/') + path)
            .header("Authorization", "Bearer $key").post(body).build() }
        catch (_: Exception) { callback(Result.failure(IllegalArgumentException("Invalid model API endpoint"))); return }
        val c = http.newCall(req)
        if (decision) c.timeout().timeout(8,java.util.concurrent.TimeUnit.SECONDS)
        calls.add(c)
        if (closed.get()) { calls.remove(c); c.cancel(); return }
        c.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                calls.remove(call)
                if (!closed.get()) callback(Result.failure(IllegalStateException("Model request failed")))
            }
            override fun onResponse(call: Call, response: Response) {
                try { response.use {
                    if (closed.get()) return
                    val result = runCatching {
                        if (!it.isSuccessful) error("Model API HTTP ${it.code}")
                        val source = it.body?.source() ?: error("Empty model response")
                        if (source.request(1_048_577)) error("Model response too large")
                        source.readUtf8()
                    }
                    callback(result)
                } } finally { calls.remove(call) }
            }
        })
    }
    fun cancelPending() { generation.incrementAndGet(); calls.toList().forEach { it.cancel() }; mcp?.cancelPending() }
    fun close() { closed.set(true); cancelPending(); mcp?.close() }

    fun decide(question: DecisionQuestion, context: String, jpeg: ByteArray?, result: (Result<Double>) -> Unit) {
        val cfg = config.decider ?: run { result(Result.failure(IllegalStateException("No remote decider"))); return }
        val path = if (cfg.protocol == "decisions") "/decisions" else "/chat/completions"
        val body = try { DecisionWire.body(cfg,question,context,jpeg) }
        catch (e: Exception) { result(Result.failure(e)); return }
        request(path,body.toString().toRequestBody(jsonType),
            cfg.base,cfg.key,true) { response ->
            result(response.mapCatching { DecisionWire.parse(it,cfg.protocol,question) })
        }
    }

    fun plan(task: String, apps: Set<String>, pkg: String, width: Int, height: Int,
             jpeg: ByteArray, elements: JSONArray, history: List<String>, result: (Result<PlanStep>) -> Unit) {
        val gen = generation.get()
        fun withTools(tools: JSONArray) {
            if (closed.get() || generation.get()!=gen) return
            val body = try {
                RustBrain.objectCall("op" to "plan_body","model" to config.model,"task" to task,
                    "apps" to JSONArray(apps.toList()),"app" to pkg,"width" to width,"height" to height,
                    "image" to RustBrain.image(jpeg),"elements" to elements,"history" to JSONArray(history),
                    "stream" to config.streaming,"tools" to tools)
            } catch (e: Exception) { result(Result.failure(e)); return }
            request("/chat/completions",body.toString().toRequestBody(jsonType)) { response ->
                if (closed.get() || generation.get()!=gen) return@request
                result(response.mapCatching { raw ->
                    val parsed = RustBrain.objectCall("op" to "plan_parse","raw" to raw,"tools" to tools)
                    val line = parsed.getString("line")
                    val tool = parsed.optJSONObject("tool")
                    require(tool != null || Lines.parse(line) != null) { "Unsupported Android command" }
                    PlanStep(line,parsed.getBoolean("risky"),tool)
                })
            }
        }
        if (mcp == null) withTools(JSONArray())
        else mcp.discover { catalog ->
            if (closed.get() || generation.get()!=gen) return@discover
            catalog.fold({ withTools(it) },{ result(Result.failure(it)) })
        }
    }
    fun callTool(tool: JSONObject,result: (Result<String>) -> Unit) {
        val client = mcp ?: run { result(Result.failure(IllegalStateException("MCP is not configured"))); return }
        client.call(tool,result)
    }
    fun transcribe(pcm: ByteArray, result: (Result<String>) -> Unit) {
        if (config.sttModel.isBlank()) { result(Result.failure(IllegalStateException("Configure a transcription model"))); return }
        val body = try { MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model",config.sttModel)
            .addFormDataPart("file","speech.wav",Wave.pcm16(pcm).toRequestBody("audio/wav".toMediaType())).build() }
        catch (e: Exception) { result(Result.failure(e)); return }
        request("/audio/transcriptions",body) { response ->
            result(response.mapCatching { RustBrain.call("op" to "transcript_parse","raw" to it) as String })
        }
    }
}
