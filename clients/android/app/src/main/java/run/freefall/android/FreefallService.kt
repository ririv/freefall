package run.freefall.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.media.AudioRecord
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioAttributes
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import okio.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import okhttp3.*
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class FreefallService : AccessibilityService() {
    companion object { @Volatile var instance: FreefallService? = null; private set }
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).pingInterval(15, TimeUnit.SECONDS).build()
    @Volatile private var socket: WebSocket? = null
    private var session: String? = null
    private var direct: DirectBrain? = null
    private var directBusy = false
    private var directTask = ""
    private var rustTask: RustTask? = null
    private var directFrameSeq = 0
    private var directAfter = 0
    private var directId: String? = null
    private var round: DirectRound? = null
    private class DirectRound(val frame: Snapshot, val jpeg: ByteArray, val table: JSONArray,
                              val remote: Boolean) {
        var step: PlanStep? = null // only for stale-screen evidence
        var replanChecked = false // avoid repeated host JNI calls for the same observation
    }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastPublished = 0.0
    private var lastTable = ""
    private var lastGrid: ByteArray? = null
    private var lastUiEvent = 0L
    private var lastWindowEvent = 0L
    private var useProjection = false
    private var projectionVerified = 0L
    private var verifiedPackage = ""
    private var fastUntil = 0L
    private var target = ""
    private var task = ""
    private var drive = false
    @Volatile private var active = false
    @Volatile private var epoch = 0
    private var allowedApps: Set<String> = emptySet()
    private var voiceEnabled = false
    private var liveRequested = false
    private var liveReady = false
    @Volatile private var recording = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioWorker: Thread? = null
    private var liveInput: LiveSpeech? = null
    private var liveOutput: LiveSpeech? = null
    private val audioSequence = AtomicInteger()
    private val playback = Executors.newSingleThreadExecutor()
    private val playbackEpoch = java.util.concurrent.atomic.AtomicInteger()
    private val queuedAudio = AtomicInteger()
    @Volatile private var player: AudioTrack? = null
    private var lastAllowed = 0L
    private var lastCapturePackage = ""
    private var started = 0L
    private var seq = 0
    private var sentTask = false
    private var captureBusy = false
    private var entered = false
    private val frames = LinkedHashMap<Int, Snapshot>()
    private var overlay: LinearLayout? = null
    private var status: TextView? = null
    private var decision: LinearLayout? = null
    private var pending = false
    private val seen = HashSet<String>()
    private data class NodeRef(val path: List<Int>, val id: String, val role: String, val title: String, val bounds: Rect)
    private data class Snapshot(val seq: Int, val width: Int, val height: Int, val realW: Int, val realH: Int,
                                val time: Double, val pkg: String, val grid: ByteArray, val refs: Map<Int, NodeRef>)
    private fun now() = SystemClock.elapsedRealtime() / 1000.0
    private fun json(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { (k,v) -> put(k, v ?: JSONObject.NULL) } }
    private fun array(vararg values: Any) = JSONArray().apply { values.forEach { put(it) } }
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (active && event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            lastWindowEvent = SystemClock.elapsedRealtime()
        if (active && event?.packageName?.toString() in allowedApps &&
            event?.eventType in setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)) lastUiEvent = SystemClock.elapsedRealtime()
    }
    override fun onInterrupt() { stopSession() }
    override fun onDestroy() { stopSession(); instance = null; http.dispatcher.executorService.shutdown(); playback.shutdownNow(); super.onDestroy() }

    fun startSession(pkgs: List<String>, request: String, allowDrive: Boolean, url: String, token: String, voice: Boolean, live: Boolean, config: DirectConfig? = null, projection: Boolean = false) {
        stopSession()
        epoch++
        val generation = epoch
        if ((if (config == null) Endpoint.validate(url, token) else config.validation()) != null || pkgs.isEmpty()) return
        allowedApps = pkgs.toSet()
        target = pkgs.first(); task = request; drive = allowDrive; started = SystemClock.elapsedRealtime()
        lastAllowed = started; lastCapturePackage = ""
        voiceEnabled = voice; liveRequested = live; liveReady = false; audioSequence.set(0)
        useProjection = projection; projectionVerified = 0; verifiedPackage = ""; lastWindowEvent = started
        active = true; entered = false; seq = 0; sentTask = false; captureBusy = false
        frames.clear(); seen.clear()
        lastPublished = 0.0; lastTable = ""; lastGrid = null; lastUiEvent = started; fastUntil = started + 2000
        directTask = if (config != null) request else ""; directAfter = 0; rustTask = null
        directBusy = false; directId = null; round = null; ttsReady = false
        try { showOverlay() } catch (_: Exception) { stopSession(); return }
        if (config != null) {
            direct = DirectBrain(config,http.newBuilder().readTimeout(22,TimeUnit.SECONDS).callTimeout(30,TimeUnit.SECONDS).build())
            rustTask = try { RustTask(request, config.decider != null,drive,0) }
            catch (_: Exception) { fail("Rust Brain initialization failed"); return }
            session = "direct"
            if (config.speak) {
                tts = TextToSpeech(this) { result ->
                    main.post { if (active && generation == epoch) ttsReady = result == TextToSpeech.SUCCESS }
                }
            }
            update("Direct model · open allowed app")
            main.postDelayed({ if (active && generation == epoch) tick(generation) }, 500)
            return
        }
        update("Connecting to Brain")
        val builder = Request.Builder().url(url)
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        socket = http.newWebSocket(builder.build(),
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { main.post {
                    if (!active || generation != epoch) { ws.close(1000, "stopped"); return@post }
                    send("session.create", json("client" to "freefall-android/0.2", "platform" to "android",
                        "modes" to array("dry-run", "drive"), "mode" to if (drive) "drive" else "dry-run",
                        "drive_consent" to drive, "confirmations" to true,
                        "android_apps" to JSONArray(allowedApps.toList()),
                        "capture" to "screen", "capabilities" to if (liveRequested) array("ax.elements", "live", "voice.out") else array("ax.elements"),
                        "input_backend" to "android-accessibility", "app_notes" to false))
                    update("Connected · open allowed app")
                } }
                override fun onMessage(ws: WebSocket, text: String) { main.post {
                    if (!active || generation != epoch) return@post
                    try { receive(JSONObject(text)) } catch (_: Exception) { stopSession() }
                } }
                override fun onMessage(ws: WebSocket, bytes: ByteString) {
                    if (active && generation == epoch && liveRequested) playVoice(bytes, generation)
                }
                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { main.post {
                    if (generation == epoch && active) fail("Brain connection failed")
                } }
                override fun onClosed(ws: WebSocket, code: Int, reason: String) { main.post {
                    if (generation == epoch && active) fail("Brain disconnected")
                } }
            })
        main.postDelayed({ if (active && generation == epoch) tick(generation) }, 500)
    }

    private fun send(type: String, data: JSONObject): Boolean {
        if (!active) return false
        return socket?.send(json("type" to type, "ts" to now(), "data" to data,
            "session" to session).toString()) == true
    }

    private fun showOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 4, 12, 4)
            setBackgroundColor(0xff203042.toInt())
        }
        status = TextView(this).apply { setTextColor(-1); text = "Freefall"; maxWidth = 650 }
        layout.addView(status)
        val stop = Button(this).apply { text = "Stop Freefall"; setOnClickListener { stopSession() } }
        layout.addView(stop)
        if (voiceEnabled) {
            val talk = Button(this).apply {
                text = "Hold to talk"
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { beginVoice(); true }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { endVoice(); true }
                        else -> true
                    }
                }
            }
            layout.addView(talk)
        }
        decision = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(decision)
        val p = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.END
        }
        wm.addView(layout, p)
        overlay = layout
    }
    private fun update(message: String) { status?.text = message.take(160) }
    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopSession()
    }
    fun stopSession(notify: Boolean = true) {
        if (active && notify) send("computer.input.nack", json("scope" to "escape", "cmd_ids" to array(), "released" to array()))
        active = false; epoch++; pending = false; captureBusy = false
        useProjection = false; stopService(Intent(this,ProjectionService::class.java))
        direct?.close(); direct = null; directBusy = false; directId = null; round = null; directTask = ""; rustTask = null
        tts?.stop(); tts?.shutdown(); tts = null; ttsReady = false
        endVoice(); recorder = null; liveInput?.close(); liveInput = null; liveOutput?.close(); liveOutput = null
        stopService(Intent(this, MicService::class.java))
        player?.let { try { it.pause(); it.flush(); it.release() } catch (_: Exception) {} }
        player = null; liveReady = false; allowedApps = emptySet()
        socket?.close(1000, "user stopped"); socket = null; session = null
        frames.clear(); seen.clear()
        overlay?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {} }
        overlay = null; status = null; decision = null
    }
    private fun foreground(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.takeIf { it.packageName?.toString() in allowedApps }
    }
    private fun secure(root: AccessibilityNodeInfo): Boolean {
        // Conservative: never capture a window displaying a password field.
        val todo = ArrayDeque<AccessibilityNodeInfo>(); todo.add(root)
        var count = 0
        while (todo.isNotEmpty()) {
            if (++count > 2000) return true
            val node = todo.removeFirst()
            if (node.isVisibleToUser && node.isPassword) return true
            for (i in 0 until node.childCount) node.getChild(i)?.let { todo.add(it) }
        }
        return false
    }

    private fun tick(gen: Int) {
        if (!active || gen != epoch) return
        val clock = SystemClock.elapsedRealtime()
        val fast = clock < fastUntil || clock-lastUiEvent < 1500 || recording || liveReady ||
            (direct != null && directTask.isNotBlank())
        main.postDelayed({ tick(gen) }, if (fast) (if (useProjection) 160 else 400) else 900)
        if (useProjection && !ProjectionService.ready && entered) { fail("Screen sharing ended"); return }
        if (SystemClock.elapsedRealtime() - started > 10 * 60_000) { fail("Session expired"); return }
        val root = foreground()
        if (root == null) {
            if (recording) endVoice()
            if (SystemClock.elapsedRealtime() - lastAllowed > (if (entered) 8000 else 60_000))
                fail("No approved app in foreground")
            else if (!pending) update("Paused outside approved apps")
            return
        }
        entered = true
        lastAllowed = SystemClock.elapsedRealtime()
        target = root.packageName.toString()
        if (secure(root)) { fail("Screen contains a password field"); return }
        if (session == null || captureBusy || pending) return
        captureBusy = true
        val capturedAt = now()
        val capturedPackage = target
        // A window transition and periodic check use the accessibility API first.
        // A protected-window failure terminates the session, never falls back to projection.
        val verified = useProjection && ProjectionService.ready && verifiedPackage == capturedPackage &&
            projectionVerified >= lastWindowEvent && clock-projectionVerified < 1000
        if (verified) {
            val p = ProjectionService.instance
            if (p == null) { captureBusy = false; return }
            p.capture { raw ->
                if (raw == null) { if (gen == epoch) captureBusy = false; return@capture }
                processFrame(raw,gen,capturedPackage,capturedAt,true)
            }
            return
        }
        val verificationStarted = clock
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) {
                if (gen != epoch) return
                captureBusy = false
                if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return
                fail("Screen capture unavailable ($errorCode)")
            }
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                try {
                    if (!active || gen != epoch) return
                    val hardware = Bitmap.wrapHardwareBuffer(buffer,result.colorSpace) ?: return
                    val raw = try { hardware.copy(Bitmap.Config.ARGB_8888,false) } finally { hardware.recycle() }
                    if (useProjection && verificationStarted >= lastWindowEvent &&
                        foreground()?.packageName?.toString() == capturedPackage) {
                        projectionVerified = verificationStarted; verifiedPackage = capturedPackage
                    }
                    processFrame(raw,gen,capturedPackage,capturedAt,false)
                } catch (_: Exception) { if (gen == epoch) fail("Capture failed") }
                finally { buffer.close(); if (gen == epoch) captureBusy = false }
            }
        })
    }
    private fun processFrame(raw: Bitmap, gen: Int, capturedPackage: String, capturedAt: Double, projected: Boolean) {
        var scaledForCleanup: Bitmap? = null
        try {
            if (!active || gen != epoch || pending) return
            val current = foreground() ?: return
            if (current.packageName?.toString() != capturedPackage) return
            if (projected && (projectionVerified < lastWindowEvent || !ProjectionService.ready)) return
            target = capturedPackage
            if (secure(current)) { fail("Sensitive screen"); return }
                    val ratio = minOf(1.0, 1280.0 / maxOf(raw.width, raw.height))
                    val w = (raw.width * ratio).roundToInt(); val h = (raw.height * ratio).roundToInt()
                    val scaled = Bitmap.createScaledBitmap(raw, w, h, true).also { scaledForCleanup = it }
                    val sample = Bitmap.createScaledBitmap(scaled,VisualGuard.EDGE,VisualGuard.EDGE,true)
                    val pixels = IntArray(VisualGuard.EDGE*VisualGuard.EDGE)
                    sample.getPixels(pixels,0,VisualGuard.EDGE,0,0,VisualGuard.EDGE,VisualGuard.EDGE)
                    val grid = ByteArray(pixels.size) { i ->
                        val rgb = pixels[i]
                        ((77*((rgb shr 16) and 255)+150*((rgb shr 8) and 255)+29*(rgb and 255)) shr 8).toByte()
                    }
                    if (sample !== scaled && sample !== raw) sample.recycle()
                    if (projected && grid.all { (it.toInt() and 255) < 8 }) { fail("Blank or protected projection"); return }
                    val realW = raw.width; val realH = raw.height
                    val captured = capturedAt
                    val table = JSONArray()
                    val refs = collect(current, w, h, realW, realH, table)
                    val signature = table.toString()
                    val changed = lastCapturePackage != capturedPackage || signature != lastTable ||
                        FrameGate.changed(lastGrid, grid)
                    if (changed) fastUntil = SystemClock.elapsedRealtime()+1500
                    // Keep fresh observations for action revalidation. Avoid redundant network
                    // frames on static screens, but publish a heartbeat and on post-action refresh.
                    val publish = changed || captured-lastPublished >= 1.2 || !sentTask ||
                        (direct != null && directTask.isNotBlank() && !directBusy)
                    if (!publish) return
                    val payload = ByteArrayOutputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it); it.toByteArray() }
                    val n = ++seq
                    if (lastCapturePackage != capturedPackage) {
                        frames.clear()
                        lastCapturePackage = capturedPackage
                    }
                    val snapshot = Snapshot(n, w, h, realW, realH, captured, capturedPackage, grid, refs)
                    frames[n] = snapshot
                    while (frames.size > (if (useProjection) 160 else 80)) frames.remove(frames.keys.first())
                    lastPublished = captured; lastTable = signature; lastGrid = grid
                    if (direct != null) {
                        if (!sentTask && directTask.isBlank()) update("Ready · hold Talk")
                        sentTask = true
                        if (directTask.isNotBlank() && !directBusy && !recording && n > directAfter)
                            directPlan(snapshot,payload,table)
                        else if (directBusy) watchDirect(snapshot,payload,table)
                        return
                    }
                    if ((socket?.queueSize() ?: Long.MAX_VALUE) > 2_000_000L ||
                        socket?.send(Wire.media(1, now(), n, payload).toByteString()) != true) {
                        fail("Connection backpressure"); return
                    }
                    send("media.frame.meta", json("seq" to n, "width" to w, "height" to h, "display" to 0,
                        "scale" to 1, "captured" to captured))
                    send("client.state", json("held" to array(), "pointer" to json("x" to w/2, "y" to h/2),
                        "frontmost_app" to target, "drive_consent" to drive))
                    send("ax.elements", json("table" to "t$n", "frame_seq" to n, "frame" to array(w,h),
                        "elements" to table, "truncated" to (refs.size >= 150)))
                    if (!sentTask) {
                        sentTask = true
                        if (liveRequested) {
                            send("live.start", json("speak" to true))
                            update("Starting Live")
                        } else if (task.isNotBlank()) {
                            send("input.text.append", json("text" to task))
                            update(if (drive) "Working automatically" else "Dry run")
                        } else update("Ready · hold Talk")
                    }
        } catch (_: Exception) { if (gen == epoch) fail("Capture failed") }
        finally {
            if (scaledForCleanup != null && scaledForCleanup !== raw) scaledForCleanup?.recycle()
            raw.recycle()
            if (gen == epoch) captureBusy = false
        }
    }
    private fun role(n: AccessibilityNodeInfo) = when {
        n.isEditable -> "field"
        n.isCheckable -> "checkbox"
        n.isClickable -> "button"
        n.isScrollable -> "scrollarea"
        else -> "text"
    }
    private fun title(n: AccessibilityNodeInfo) = (n.contentDescription ?: n.text ?: "").toString().take(160)
    private fun collect(root: AccessibilityNodeInfo, w: Int, h: Int, rw: Int, rh: Int, out: JSONArray): Map<Int, NodeRef> {
        val refs = linkedMapOf<Int, NodeRef>()
        val todo = ArrayDeque<Pair<AccessibilityNodeInfo, List<Int>>>()
        todo.add(root to emptyList())
        var visited = 0
        while (todo.isNotEmpty() && refs.size < 150 && visited++ < 2000) {
            val (node, path) = todo.removeFirst()
            if (node.isPassword || node.packageName?.toString() != target) continue
            if (node.isVisibleToUser && (node.isClickable || node.isEditable || node.isScrollable || title(node).isNotBlank())) {
                val rect = Rect(); node.getBoundsInScreen(rect)
                if (rect.intersect(0, 0, rw, rh)) {
                    val k = refs.size + 1
                    val ref = NodeRef(path, node.viewIdResourceName.orEmpty(), role(node), title(node), Rect(rect))
                    refs[k] = ref
                    out.put(json("n" to k, "role" to ref.role, "title" to ref.title, "enabled" to node.isEnabled,
                        "x" to (rect.left * w/rw), "y" to (rect.top*h/rh),
                        "w" to maxOf(1,rect.width()*w/rw), "h" to maxOf(1,rect.height()*h/rh)))
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { todo.add(it to (path+i)) }
        }
        return refs
    }

    private fun receive(message: JSONObject) {
        val d = message.getJSONObject("data")
        when (message.getString("type")) {
            "session.created" -> session = d.getString("session")
            "computer.label.updated" -> if (!pending) update(d.optString("label", "Working"))
            "say" -> if (!pending) update(d.optString("text"))
            "error" -> { if (!pending) update(d.optString("message", "Brain error")) }
            "task.updated" -> if (d.optString("title") == task && d.optString("state") in setOf("done", "stopped")) {
                update(d.optString("state")); val gen = epoch
                main.postDelayed({ if (gen == epoch && !voiceEnabled) stopSession(false) }, 1200)
            }
            "confirm.request" -> {
                val id = d.getString("confirm_id")
                // Only the Brain risk gate asks; everyday authorized actions execute directly.
                approve("Brain: " + d.optString("summary"), minOf(20L, d.optLong("countdown_s", 20L)).coerceAtLeast(1)) {
                    send("confirm.reply", json("confirm_id" to id, "approved" to it))
                }
            }
            "live.state" -> {
                liveReady = d.optBoolean("on")
                update(if (liveReady) "Live ready · hold Talk" else d.optString("error", "Live stopped"))
                if (!liveReady) endVoice()
            }
            "live.transcript" -> if (!pending) update(d.optString("text"))
            "computer.commands" -> {
                val cmds = d.getJSONArray("cmds")
                if (cmds.length() != 1) { fail("Unexpected command batch"); return }
                handle(cmds.getJSONObject(0))
            }
        }
    }

    private fun approve(label: String, timeout: Long = 20, result: (Boolean) -> Unit) {
        if (pending || !active || !drive) { result(false); return }
        pending = true
        val gen = epoch
        val container = decision ?: run { pending = false; result(false); return }
        var answered = false
        fun answer(yes: Boolean) {
            if (answered || gen != epoch || !active) return
            answered = true
            container.removeAllViews(); pending = false; update("Working")
            result(yes)
        }
        container.addView(TextView(this).apply { text = label.take(320); setTextColor(-1); maxWidth = 650 })
        container.addView(Button(this).apply { text = "Approve"; setOnClickListener { answer(true) } })
        container.addView(Button(this).apply { text = "Deny"; setOnClickListener { answer(false) } })
        main.postDelayed({ answer(false) }, timeout * 1000)
    }
    private fun decisionContext(task: String, frame: Snapshot, table: JSONArray, detail: String = "") =
        RustBrain.call("op" to "decision_context","task" to task,"app" to frame.pkg,
            "width" to frame.width,"height" to frame.height,"elements" to table,
            "history" to JSONArray(rustTask?.history.orEmpty()),"detail" to detail) as String

    private fun taskEvent(kind: String,vararg fields: Pair<String, Any?>): JSONObject? =
        try { requireNotNull(rustTask).event(kind,*fields) }
        catch (_: Exception) { finishDirect("Rust Brain task state error"); null }

    private fun isCurrent(r: DirectRound, gen: Int) = active && gen == epoch && round === r

    private fun directPlan(frame: Snapshot, jpeg: ByteArray, table: JSONArray) {
        val brain = direct ?: return
        val begin = taskEvent("begin","seq" to frame.seq) ?: return
        if (begin.getString("effect") == "finish") { finishDirect(begin.optString("reason")); return }
        directBusy = true
        val gen = epoch
        val r = DirectRound(frame,jpeg,table,brain.hasDecider)
        round = r
        update("Planning · step ${begin.getInt("turn")}")
        // Rust decides which model effects to start. The host only transports
        // concurrent requests and returns their results to the serialized reducer.
        if (begin.getBoolean("check_done")) brain.decide(DecisionQuestion.DONE,decisionContext(directTask,frame,table),jpeg) { result ->
            main.post {
                if (!isCurrent(r,gen)) return@post
                taskEvent("done","seq" to frame.seq,"value" to result.getOrNull()) ?: return@post
                maybeDispatch(r,gen)
            }
        }
        brain.plan(directTask,allowedApps,frame.pkg,frame.width,frame.height,jpeg,table,rustTask?.history.orEmpty()) { result ->
            main.post {
                if (!isCurrent(r,gen)) return@post
                val step = result.getOrElse { finishDirect(it.message ?: "Model error"); return@post }
                if (step.tool == null && Lines.parse(step.line) == null) { finishDirect("Invalid model command"); return@post }
                r.step = step
                val next = taskEvent("plan","seq" to frame.seq,
                    "step" to json("line" to step.line,"risky" to step.risky,"tool" to step.tool)) ?: return@post
                if (next.getString("effect") == "check_risk") {
                    brain.decide(DecisionQuestion.RISK,decisionContext(directTask,frame,table,
                        "Proposed action: "+step.line),jpeg) { decision ->
                        main.post {
                            if (!isCurrent(r,gen)) return@post
                            taskEvent("risk","seq" to frame.seq,"value" to decision.getOrNull()) ?: return@post
                            maybeDispatch(r,gen)
                        }
                    }
                }
                maybeDispatch(r,gen)
            }
        }
    }

    private fun watchDirect(frame: Snapshot, jpeg: ByteArray, table: JSONArray) {
        val r = round ?: return
        val brain = direct ?: return
        if (!r.remote || r.replanChecked || pending || frame.seq <= r.frame.seq) return
        if (frame.pkg == r.frame.pkg && frame.refs == r.frame.refs &&
            !FrameGate.changed(r.frame.grid,frame.grid)) return
        val effect = taskEvent("changed","seq" to r.frame.seq) ?: return
        if (effect.getString("effect") != "check_replan") return
        r.replanChecked = true
        val gen = epoch
        brain.decide(DecisionQuestion.REPLAN,decisionContext(directTask,frame,table,
            "Original app: ${r.frame.pkg}; pending plan: ${r.step?.line ?: "being generated"}"),jpeg) { result ->
            main.post {
                if (!isCurrent(r,gen)) return@post
                val next = taskEvent("replan","seq" to r.frame.seq,"value" to result.getOrNull()) ?: return@post
                if (next.getString("effect") == "retry") restartDirect(next.getString("reason"))
                else maybeDispatch(r,gen)
            }
        }
    }

    private fun restartDirect(reason: String) {
        taskEvent("restart","seq" to seq,"reason" to reason) ?: return
        round = null; directId = null; directBusy = false; directAfter = seq
        direct?.cancelPending(); update(reason)
    }

    private fun maybeDispatch(r: DirectRound, gen: Int) {
        if (!isCurrent(r,gen)) return
        val current = foreground()
        if (current == null || secure(current)) { finishDirect("Screen outside approved scope"); return }
        if (current.packageName?.toString() != r.frame.pkg) { restartDirect("Foreground changed; re-plan"); return }
        val next = taskEvent("poll","seq" to r.frame.seq) ?: return
        when (next.getString("effect")) {
            "wait" -> return
            "retry" -> { restartDirect(next.getString("reason")); return }
            "finish" -> {
                val parsed = next.optJSONObject("step")?.optString("line")?.let { Lines.parse(it) }
                val answer = parsed?.takeIf { it.verb == "done" }?.text
                    ?: next.optString("reason","Task completed")
                finishDirect(if (next.optBoolean("unverified")) "$answer (completion not independently verified)" else answer)
                return
            }
            "execute" -> Unit
            else -> { finishDirect("Unexpected Rust Brain effect"); return }
        }
        val stepJson = next.getJSONObject("step")
        val step = PlanStep(stepJson.getString("line"),stepJson.getBoolean("risky"),stepJson.optJSONObject("tool"))
        if (step.tool != null) { dispatchTool(r,gen,step); return }
        val action = Lines.parse(step.line) ?: run { finishDirect("Invalid model command"); return }
        round = null
        val frame = r.frame
        val id = "direct-${frame.seq}-${rustTask?.turns}"
        directId = id; directFrameSeq = frame.seq
        val cmd = json("cmd_id" to id,"mode" to if (drive) "drive" else "dry-run",
            "line" to step.line,"frame_seq" to frame.seq)
        action.element?.let { cmd.put("element",json("table" to "t${frame.seq}","n" to it)) }
        val hit = if (action.element != null) frame.refs[action.element] else
            if (action.args.size >= 2) frame.refs.values.filter {
                it.bounds.contains(action.args[0]*frame.realW/frame.width,action.args[1]*frame.realH/frame.height)
            }.minByOrNull { it.bounds.width().toLong()*it.bounds.height() } else null
        val sensitive = RiskWords.matches(action.text.orEmpty()+" "+hit?.title.orEmpty()) ||
            (action.verb in setOf("click","double") && hit == null &&
                RiskWords.matches(frame.refs.values.joinToString(" ") { it.title }))
        if (drive && (next.getBoolean("confirm") || sensitive)) {
            approve("Confirm consequential or unverified action: "+step.line) { yes ->
                if (yes) handle(cmd) else finishDirect("Action declined")
            }
        } else handle(cmd)
    }

    private fun dispatchTool(r: DirectRound,gen: Int,step: PlanStep) {
        val brain = direct ?: return
        val tool = step.tool ?: return
        round = null
        val id = "tool-${r.frame.seq}-${rustTask?.turns}"
        directId = id; directFrameSeq = r.frame.seq
        if (!drive) { ack(id,true,output="Dry run: tool not called"); return }
        // External tool arguments are visible before approval; normal UI
        // navigation remains automatic. Never call tools in Dry Run.
        val summary = tool.getString("name")+" "+tool.getJSONObject("arguments").toString()
        if (summary.length > 300) { ack(id,false,"Tool arguments exceed approval display limit"); return }
        approve("MCP: "+summary) { yes ->
            if (!yes) { finishDirect("Tool call declined"); return@approve }
            if (!active || gen != epoch || foreground()?.let { !secure(it) } != true) {
                finishDirect("MCP call canceled: screen outside scope"); return@approve
            }
            brain.callTool(tool) { result -> main.post {
                if (!active || gen != epoch || directId != id) return@post
                ack(id,result.isSuccess,if (result.isFailure) "MCP call failed" else null,
                    output=result.getOrNull())
            } }
        }
    }

    private fun finishDirect(message: String) {
        round = null; direct?.cancelPending()
        runCatching { rustTask?.event("finish") }; rustTask = null
        directTask = ""; directBusy = false; directId = null
        update(message)
        val brain = direct
        val gen = epoch
        if (brain?.realtimeSpeak == true) {
            liveOutput?.close()
            val output = brain.liveSpeech()
            liveOutput = output
            output.speak(message,{ pcm ->
                if (active && gen == epoch) playVoice(Wire.media(3,now(),0,pcm).toByteString(),gen)
            }) { result -> main.post {
                if (!active || gen != epoch || liveOutput !== output) return@post
                liveOutput = null
                if (result.isFailure && ttsReady) tts?.speak(message.take(1000),TextToSpeech.QUEUE_FLUSH,null,"result-$epoch")
                if (!voiceEnabled) main.postDelayed({ if (gen == epoch) stopSession(false) },if (result.isSuccess) 5000 else 10000)
            } }
        } else {
            if (ttsReady) tts?.speak(message.take(1000),TextToSpeech.QUEUE_FLUSH,null,"result-$epoch")
            if (!voiceEnabled) main.postDelayed({ if (gen == epoch) stopSession(false) },if (ttsReady) 10000 else 3000)
        }
    }
    private fun ack(id: String, ok: Boolean, error: String? = null, openedApp: String? = null, output: String? = null) {
        fastUntil = SystemClock.elapsedRealtime()+2000
        if (direct != null && id == directId) {
            directId = null; directBusy = false; directAfter = seq
            taskEvent("ack","seq" to directFrameSeq,"ok" to ok,"error" to error,"after" to seq,"output" to output) ?: return
            // Let UI transition settle; next model request observes a newer frame.
            directBusy = true
            val gen = epoch
            main.postDelayed({ if (gen == epoch && active) directBusy = false },450)
            return
        }
        val r = json("cmd_id" to id, "ok" to ok, "at" to now())
        if (error != null) r.put("error", error)
        if (openedApp != null) r.put("observed", json("opened_app" to openedApp))
        send("computer.command.results", json("results" to array(r)))
    }
    private fun handle(cmd: JSONObject) {
        val id = cmd.getString("cmd_id")
        if (!seen.add(id)) { ack(id,false,"duplicate"); return }
        val mode = cmd.optString("mode")
        if (mode != (if (drive) "drive" else "dry-run")) { ack(id,false,"mode_mismatch"); return }
        val line = cmd.getString("line")
        val action = Lines.parse(line) ?: run { ack(id,false,"unsupported_android_command"); return }
        if (action.verb in setOf("say", "done", "note", "inspect", "move")) {
            update(action.text ?: line); ack(id,true)
            return
        }
        if (action.verb == "wait") {
            val gen = epoch
            main.postDelayed({ if (active && epoch == gen) ack(id,true) }, action.args[0].toLong())
            return
        }
        val frame = frames[cmd.optInt("frame_seq")] ?: run { ack(id,false,"stale_target"); return }
        if (!drive) { update("Would: $line"); ack(id,true); return }
        if (pending || (recording && !liveRequested)) { ack(id,false,"user_busy"); return }
        update("Executing: " + line.take(120))
        execute(id, cmd, action, frame)
    }
    private fun execute(id: String, wire: JSONObject, a: Action, f: Snapshot) {
        val root = foreground()
        if (root == null || root.packageName?.toString() != f.pkg || secure(root) || now()-f.time > 25) { ack(id,false,"stale_target"); return }
        val latest = frames.values.lastOrNull()
        if (latest == null || latest.pkg != f.pkg || latest.realW != f.realW || latest.realH != f.realH) { ack(id,false,"stale_target"); return }
        target = f.pkg
        if (a.verb == "open") {
            val pkg = a.text.orEmpty()
            if (pkg !in allowedApps) { ack(id,false,"off_target_app"); return }
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) { ack(id,false,"open_not_found"); return }
            try { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) { ack(id,false,"open_not_found"); return }
            val gen = epoch; val deadline = now() + 6
            fun poll() {
                if (!active || gen != epoch) return
                if (foreground()?.packageName?.toString() == pkg) {
                    target = pkg
                    ack(id,true,openedApp=pkg)
                } else if (now() < deadline) main.postDelayed({ poll() },150)
                else ack(id,false,"off_target_app")
            }
            poll(); return
        }
        if (a.element != null) {
            val e = wire.optJSONObject("element")
            val ref = f.refs[a.element]
            if (ref == null || e?.optString("table") != "t${f.seq}" || e?.optInt("n") != a.element) {
                ack(id,false,"stale_target"); return
            }
            var node: AccessibilityNodeInfo? = root
            for (i in ref.path) node = node?.getChild(i)
            val rect = Rect(); node?.getBoundsInScreen(rect)
            if (node == null || !node.isVisibleToUser || !node.isEnabled || node.isPassword ||
                node.packageName?.toString() != target || node.viewIdResourceName.orEmpty() != ref.id ||
                role(node) != ref.role || title(node) != ref.title || rect != ref.bounds) {
                ack(id,false,"stale_target"); return
            }
            val ok = when (a.verb) {
                "press" -> node.performAction(if (node.isEditable) AccessibilityNodeInfo.ACTION_FOCUS else AccessibilityNodeInfo.ACTION_CLICK)
                "focus" -> node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                "type" -> setText(node,a.text.orEmpty())
                else -> false
            }
            ack(id,ok,if (ok) null else "ax_action_failed"); return
        }
        if (a.verb == "type") {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val ok = node != null && node.packageName?.toString() == target && setText(node,a.text.orEmpty())
            ack(id,ok,if(ok) null else "ax_focus_failed"); return
        }
        if (a.verb == "press") {
            // Back stays user-visible; capture pauses immediately if it leaves approved apps.
            val ok = a.text == "escape" && performGlobalAction(GLOBAL_ACTION_BACK)
            ack(id,ok,if (ok) null else "unsupported_android_key"); return
        }

        fun point(x: Int,y: Int): Pair<Float,Float>? {
            if (x !in 0 until f.width || y !in 0 until f.height) return null
            val px = x.toFloat()*f.realW/f.width; val py = y.toFloat()*f.realH/f.height
            // Never inject input on the client's own stop/approval overlay.
            val pos = IntArray(2); overlay?.getLocationOnScreen(pos)
            val o = overlay
            if (o != null && px >= pos[0] && px < pos[0]+o.width && py >= pos[1] && py < pos[1]+o.height) return null
            return px to py
        }
        // Coordinates are accepted only when the exact target node still exists
        // at that point in the current accessibility tree.
        val start = point(a.args[0],a.args[1]) ?: run { ack(id,false,"invalid_target"); return }
        val hit = f.refs.values.filter { it.bounds.contains(start.first.toInt(), start.second.toInt()) }
            .minByOrNull { it.bounds.width().toLong()*it.bounds.height() }
        if (hit != null) {
            var current: AccessibilityNodeInfo? = root
            for (i in hit.path) current = current?.getChild(i)
            val bounds = Rect(); current?.getBoundsInScreen(bounds)
            if (current == null || current.isPassword || !current.isVisibleToUser || !current.isEnabled ||
                current.packageName?.toString() != target || current.viewIdResourceName.orEmpty() != hit.id ||
                title(current) != hit.title || bounds != hit.bounds) { ack(id,false,"stale_target"); return }
        } else {
            // Canvas/custom controls often have no AX child. Allow visual input only
            // if a newer frame confirms the local image region has not changed.
            val rect = Rect(); root.getBoundsInScreen(rect)
            val margin = (resources.displayMetrics.density * 32).toInt()
            rect.inset(0,margin)
            if (latest.seq <= f.seq || now()-latest.time > 1.5 ||
                !rect.contains(start.first.toInt(),start.second.toInt()) ||
                !VisualGuard.unchanged(f.grid,latest.grid,a.args[0],a.args[1],f.width,f.height)) {
                ack(id,false,"stale_target"); return
            }
        }
        val end = when (a.verb) {
            "drag" -> point(a.args[2],a.args[3])
            "scroll" -> point((a.args[0].toLong()-a.args[2]).coerceIn(0L,(f.width-1).toLong()).toInt(),
                (a.args[1].toLong()-a.args[3]).coerceIn(0L,(f.height-1).toLong()).toInt())
            else -> start
        } ?: run { ack(id,false,"invalid_target"); return }
        val rootRect = Rect(); root.getBoundsInScreen(rootRect)
        if (!rootRect.contains(end.first.toInt(),end.second.toInt())) { ack(id,false,"off_target_window"); return }
        // A drag crossing our own overlay could hit its controls, even if both endpoints are outside.
        if (end != start) {
            val pos = IntArray(2); overlay?.getLocationOnScreen(pos)
            val o = overlay
            if (o != null && (0..40).any { i ->
                    val px = start.first+(end.first-start.first)*i/40f
                    val py = start.second+(end.second-start.second)*i/40f
                    px >= pos[0] && px < pos[0]+o.width && py >= pos[1] && py < pos[1]+o.height
                }) { ack(id,false,"off_target_window"); return }
        }
        if (a.verb !in setOf("click", "double", "drag", "scroll")) { ack(id,false,"unsupported"); return }
        val path = Path().apply { moveTo(start.first,start.second); if (end != start) lineTo(end.first,end.second) }
        val builder = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path,0,
            if (end == start) 50 else 350))
        if (a.verb == "double") builder.addStroke(GestureDescription.StrokeDescription(path,150,50))
        val gen = epoch
        val accepted = dispatchGesture(builder.build(),object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { if (gen==epoch) ack(id,true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { if (gen==epoch) ack(id,false,"gesture_cancelled") }
        },main)
        if (!accepted) ack(id,false,"gesture_refused")
    }
    private fun beginVoice() {
        if (!active || !voiceEnabled || !MicService.ready || !sentTask || recording ||
            audioWorker?.isAlive == true || pending || directBusy || directTask.isNotBlank() && direct != null || (liveRequested && !liveReady) || foreground()?.let { !secure(it) } != true) return
        val gen = epoch
        val minBuffer = AudioRecord.getMinBufferSize(24000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) { update("24kHz microphone unavailable"); return }
        val rec = try { AudioRecord(MediaRecorder.AudioSource.MIC,24000,AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,maxOf(minBuffer,4800)) } catch (_: Exception) { update("Microphone unavailable"); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); update("Microphone unavailable"); return }
        try { rec.startRecording() } catch (_: Exception) { rec.release(); update("Microphone unavailable"); return }
        tts?.stop(); liveOutput?.close(); liveOutput = null
        playbackEpoch.incrementAndGet()
        runCatching { player?.pause(); player?.flush() }
        val speech = direct?.takeIf { it.realtimeEnabled }?.liveSpeech()
        if (speech != null) {
            try { speech.open(); liveInput = speech }
            catch (_: Exception) { speech.close(); rec.stop(); rec.release(); update("Realtime connection failed"); return }
        }
        recorder = rec; recording = true; update("Listening")
        audioWorker = Thread {
            val localBrain = direct
            val pcm = ByteArrayOutputStream()
            val vad = VoiceActivity()
            val buf = ByteArray(2400); val until = SystemClock.elapsedRealtime()+30_000
            try {
                while (active && gen == epoch && recording && SystemClock.elapsedRealtime() < until) {
                    val n = rec.read(buf,0,buf.size)
                    if (n <= 0) break
                    if (!active || gen != epoch || !recording) break
                    if (localBrain != null) {
                        if (pcm.size()+n > 1_440_000) break
                        pcm.write(buf,0,n-n%2)
                        if (speech != null && !speech.append(buf.copyOf(n-n%2))) break
                        if (vad.accept(buf,n)) break
                        continue
                    }
                    val ws = socket ?: break
                    if (ws.queueSize() > 1_000_000 || !ws.send(Wire.media(2,now(),audioSequence.incrementAndGet(),
                            buf.copyOf(n-n%2)).toByteString())) break
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                main.post {
                    if (gen == epoch && active) {
                        recording = false; recorder = null
                        if (localBrain != null) {
                            if (foreground()?.let { !secure(it) } != true || pcm.size() < 4800 || !vad.heardSpeech) { speech?.close(); liveInput = null; update("No speech captured"); return@post }
                            directBusy = true; update("Transcribing")
                            val onTranscript: (Result<String>) -> Unit = { result -> main.post transcript@{
                                if (!active || gen != epoch) return@transcript
                                liveInput = null; directBusy = false
                                val text = result.getOrElse { update(it.message ?: "Transcription failed"); return@transcript }
                                if (text.isBlank()) { update("No speech recognized"); return@transcript }
                                fun acceptSpeech() {
                                    directTask = text; directAfter = seq
                                    rustTask = try { RustTask(text,localBrain.hasDecider,drive,seq) }
                                    catch (_: Exception) { finishDirect("Rust Brain initialization failed"); return }
                                    update("Planning spoken task")
                                }
                                if (!localBrain.hasDecider) acceptSpeech()
                                else {
                                    directBusy = true
                                    localBrain.decide(DecisionQuestion.ADDRESSED,text,null) { decision -> main.post addressed@{
                                        if (!active || gen != epoch) return@addressed
                                        directBusy = false
                                        if (foreground()?.let { !secure(it) } != true) return@addressed
                                        if (DecisionPolicy.verifiedDone(decision.getOrNull())) acceptSpeech()
                                        else update("Speech not recognized as a task · hold Talk to retry")
                                    } }
                                }
                            } }
                            if (speech != null) speech.finish(onTranscript) else localBrain.transcribe(pcm.toByteArray(),onTranscript)
                            return@post
                        }
                        if (!liveRequested) send("input.audio.end", json())
                        else if (liveReady) {
                            // VAD providers need trailing silence to close the utterance.
                            socket?.send(Wire.media(2,now(),audioSequence.incrementAndGet(),ByteArray(48000)).toByteString())
                        }
                        update("Thinking")
                    }
                }
            }
        }.apply { start() }
    }
    private fun endVoice() {
        recording = false
        try { recorder?.stop() } catch (_: Exception) {}
    }
    private fun playVoice(bytes: ByteString, gen: Int) {
        if (bytes.size < 15 || bytes.size > 96000) return
        val b = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.BIG_ENDIAN)
        if (b.get().toInt() != 3) return
        b.double; b.int
        val data = ByteArray(b.remaining()); b.get(data)
        if (data.size % 2 != 0) return
        val voiceGen = playbackEpoch.get()
        if (queuedAudio.addAndGet(data.size) > 240000) { queuedAudio.addAndGet(-data.size); return }
        try { playback.execute {
            try {
                if (!active || gen != epoch || voiceGen != playbackEpoch.get()) return@execute
                val track = player ?: AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(4800,AudioTrack.getMinBufferSize(24000,AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT))).setTransferMode(AudioTrack.MODE_STREAM).build().also {
                        player = it; it.play()
                    }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                track.write(data,0,data.size)
            } catch (_: Exception) {} finally { queuedAudio.addAndGet(-data.size) }
        } } catch (_: Exception) { queuedAudio.addAndGet(-data.size) }
    }
    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean =
        node.isEditable && node.isEnabled && !node.isPassword &&
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)
            })
}

