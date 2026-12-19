package run.freefall.android

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Realtime WebSocket transport; Rust supplies events and validates replies.
 * One bounded push-to-talk session, or one spoken Planner result, per socket.
 * No device function calls are ever exposed to the audio model.
 */
internal class LiveSpeech(private val config: DirectConfig,private val http: OkHttpClient) {
    private var socket: WebSocket? = null
    private var ready = false
    private var stopped = false
    private var commit = false
    private var bytes = 0
    private val pending = ArrayList<String>()
    private var result: ((Result<String>) -> Unit)? = null
    private var terminal: Result<String>? = null
    private var speaking: String? = null
    private var audio: ((ByteArray) -> Unit)? = null
    private val timeout = Executors.newSingleThreadScheduledExecutor()
    private fun event(kind: String,vararg fields: Pair<String,Any?>) =
        RustBrain.objectCall("op" to "live_event","kind" to kind,*fields).toString()
    @Synchronized fun open() {
        check(socket == null && !stopped)
        val base = config.base.toHttpUrlOrNull() ?: error("Invalid API base")
        val url = base.newBuilder().addPathSegment("realtime").addQueryParameter("model",config.realtimeModel).build()
        socket = http.newWebSocket(Request.Builder().url(url).header("Authorization","Bearer ${config.key}").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket,response: Response) {
                    synchronized(this@LiveSpeech) {
                        if (stopped) { webSocket.cancel(); return }
                        try { if (!webSocket.send(event("session","model" to config.sttModel,"speech_only" to (speaking != null)))) fail() }
                        catch (_: Exception) { fail() }
                    }
                }
                override fun onMessage(webSocket: WebSocket,text: String) {
                    synchronized(this@LiveSpeech) {
                        if (stopped) return
                        try {
                            require(text.length <= 1_048_576)
                            val ev = RustBrain.objectCall("op" to "live_event","kind" to "receive","event" to JSONObject(text))
                            when (ev.getString("effect")) {
                                "ready" -> {
                                    if (!ready) {
                                        ready = true
                                        val say = speaking
                                        if (say != null) {
                                            if (!webSocket.send(event("speak","text" to say))) fail()
                                        } else {
                                            pending.forEach { if (!webSocket.send(it)) error("Realtime send failed") }
                                            pending.clear()
                                            if (commit && !webSocket.send(event("commit"))) fail()
                                        }
                                    }
                                }
                                "transcript" -> if (speaking == null && commit) complete(Result.success(ev.getString("text")))
                                "audio" -> if (speaking != null) {
                                    val pcm = Base64.getDecoder().decode(ev.getString("audio"))
                                    require(pcm.size <= 96000 && pcm.size % 2 == 0)
                                    if (pcm.isNotEmpty()) audio?.invoke(pcm)
                                }
                                "done" -> if (speaking != null) {
                                    if (ev.optBoolean("ok")) complete(Result.success("")) else fail()
                                }
                                "error" -> fail()
                            }
                        } catch (_: Exception) { fail() }
                    }
                }
                override fun onFailure(webSocket: WebSocket,t: Throwable,response: Response?) { synchronized(this@LiveSpeech) { if (!stopped) fail() } }
                override fun onClosed(webSocket: WebSocket,code: Int,reason: String) { synchronized(this@LiveSpeech) { if (!stopped) fail() } }
            })
        timeout.schedule({ synchronized(this) { if (!ready && !stopped) fail() } },10,TimeUnit.SECONDS)
    }
    @Synchronized fun append(pcm: ByteArray): Boolean {
        if (stopped || commit || speaking != null || pcm.size % 2 != 0 || bytes+pcm.size > 1_440_000) return false
        bytes += pcm.size
        val message = event("append","audio" to Base64.getEncoder().encodeToString(pcm))
        val ws = socket ?: return false
        if (ready) { if (ws.queueSize()>1_000_000L || !ws.send(message)) { fail(); return false } }
        else pending.add(message)
        return true
    }
    @Synchronized fun finish(callback: (Result<String>) -> Unit) {
        terminal?.let { callback(it); return }
        if (stopped) { callback(Result.failure(IllegalStateException("Realtime closed"))); return }
        result = callback; commit = true
        if (ready && socket?.send(event("commit")) != true) { fail(); return }
        timeout.schedule({ synchronized(this) { if (!stopped) fail() } },20,TimeUnit.SECONDS)
    }
    @Synchronized fun speak(text: String,onAudio: (ByteArray) -> Unit,callback: (Result<String>) -> Unit) {
        speaking = text; audio = onAudio; result = callback
        try { open(); timeout.schedule({ synchronized(this) { if (!stopped) fail() } },45,TimeUnit.SECONDS) }
        catch (_: Exception) { fail() }
    }
    private fun fail() = complete(Result.failure(IllegalStateException("Realtime speech failed")))
    private fun complete(value: Result<String>) {
        if (stopped) return
        terminal = value; stopped = true
        socket?.cancel(); socket = null; pending.clear(); timeout.shutdownNow()
        val cb = result; result = null; audio = null
        cb?.invoke(value)
    }
    @Synchronized fun close() {
        if (stopped) return
        stopped = true; result = null; audio = null
        socket?.cancel(); socket = null; pending.clear(); timeout.shutdownNow()
    }
}
