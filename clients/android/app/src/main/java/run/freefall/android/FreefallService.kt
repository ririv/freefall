package run.freefall.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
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
    private val http = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var session: String? = null
    private var target = ""
    private var task = ""
    private var drive = false
    private var active = false
    private var epoch = 0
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
                                val time: Double, val refs: Map<Int, NodeRef>)
    private fun now() = SystemClock.elapsedRealtime() / 1000.0
    private fun json(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { (k,v) -> put(k, v ?: JSONObject.NULL) } }
    private fun array(vararg values: Any) = JSONArray().apply { values.forEach { put(it) } }
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopSession() }
    override fun onDestroy() { stopSession(); instance = null; http.dispatcher.executorService.shutdown(); super.onDestroy() }

    fun startSession(pkg: String, request: String, allowDrive: Boolean) {
        stopSession()
        epoch++
        val generation = epoch
        target = pkg; task = request; drive = allowDrive; started = SystemClock.elapsedRealtime()
        active = true; entered = false; seq = 0; sentTask = false; captureBusy = false
        frames.clear(); seen.clear()
        try { showOverlay() } catch (_: Exception) { stopSession(); return }
        update("Open $pkg")
        socket = http.newWebSocket(Request.Builder().url("ws://127.0.0.1:8765/v1/session").build(),
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { main.post {
                    if (!active || generation != epoch) { ws.close(1000, "stopped"); return@post }
                    send("session.create", json("client" to "freefall-android/0.1", "platform" to "android",
                        "modes" to array("dry-run", "drive"), "mode" to if (drive) "drive" else "dry-run",
                        "drive_consent" to drive, "confirmations" to true, "target_app" to target,
                        "capture" to "screen", "capabilities" to array("ax.elements"),
                        "input_backend" to "android-accessibility", "app_notes" to false))
                    update("Connected · open target app")
                } }
                override fun onMessage(ws: WebSocket, text: String) { main.post {
                    if (!active || generation != epoch) return@post
                    try { receive(JSONObject(text)) } catch (_: Exception) { stopSession() }
                } }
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
        socket?.close(1000, "user stopped"); socket = null; session = null
        frames.clear(); seen.clear()
        overlay?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {} }
        overlay = null; status = null; decision = null
    }
    private fun foreground(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.takeIf { it.packageName?.toString() == target }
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
        main.postDelayed({ tick(gen) }, 600)
        if (SystemClock.elapsedRealtime() - started > 10 * 60_000) { fail("Session expired"); return }
        val root = foreground()
        if (root == null) {
            if (entered || SystemClock.elapsedRealtime() - started > 60_000) fail("Target app is no longer foreground")
            return
        }
        entered = true
        if (secure(root)) { fail("Screen contains a password field"); return }
        if (session == null || captureBusy || pending) return
        captureBusy = true
        val capturedAt = now()
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) {
                if (gen != epoch) return
                captureBusy = false
                // Secure surfaces and permission failures must not be bypassed.
                fail("Screen capture unavailable ($errorCode)")
            }
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                try {
                    if (!active || gen != epoch) return
                    val current = foreground() ?: run { fail("Target changed during capture"); return }
                    if (secure(current)) { fail("Sensitive screen"); return }
                    val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return
                    val raw = hardware.copy(Bitmap.Config.ARGB_8888, false)
                    hardware.recycle()
                    val ratio = minOf(1.0, 1280.0 / maxOf(raw.width, raw.height))
                    val w = (raw.width * ratio).roundToInt(); val h = (raw.height * ratio).roundToInt()
                    val scaled = Bitmap.createScaledBitmap(raw, w, h, true)
                    val payload = ByteArrayOutputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it); it.toByteArray() }
                    val realW = raw.width; val realH = raw.height
                    if (scaled !== raw) scaled.recycle()
                    raw.recycle()
                    val n = ++seq
                    val captured = capturedAt
                    val table = JSONArray()
                    val refs = collect(current, w, h, realW, realH, table)
                    val snapshot = Snapshot(n, w, h, realW, realH, captured, refs)
                    frames[n] = snapshot
                    while (frames.size > 12) frames.remove(frames.keys.first())
                    if ((socket?.queueSize() ?: Long.MAX_VALUE) > 2_000_000L ||
                        socket?.send(Wire.media(1, now(), n, payload).toByteString()) != true) {
                        fail("Connection backpressure"); return
                    }
                    send("media.frame.meta", json("seq" to n, "width" to w, "height" to h, "display" to 0,
                        "scale" to 1, "captured" to captured))
                    send("ax.elements", json("table" to "t$n", "frame_seq" to n, "frame" to array(w,h),
                        "elements" to table, "truncated" to (refs.size >= 150)))
                    send("client.state", json("held" to array(), "pointer" to json("x" to w/2, "y" to h/2),
                        "frontmost_app" to target, "drive_consent" to drive))
                    if (!sentTask) {
                        sentTask = true
                        send("input.text.append", json("text" to task))
                        update("Working · ${if (drive) "approve each action" else "dry run"}")
                    }
                } catch (_: Exception) { if (gen == epoch) fail("Capture failed") }
                finally { buffer.close(); if (gen == epoch) captureBusy = false }
            }
        })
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
                main.postDelayed({ if (gen == epoch) stopSession(false) }, 1200)
            }
            "confirm.request" -> {
                val id = d.getString("confirm_id")
                // Brain's risk prompt is separate from the client's per-action consent.
                approve("Brain: " + d.optString("summary"), minOf(20L, d.optLong("countdown_s", 20L)).coerceAtLeast(1)) {
                    send("confirm.reply", json("confirm_id" to id, "approved" to it))
                }
            }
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
    private fun ack(id: String, ok: Boolean, error: String? = null) {
        val r = json("cmd_id" to id, "ok" to ok, "at" to now())
        if (error != null) r.put("error", error)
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
        approve(line) { yes ->
            if (!yes) ack(id,false,"user_denied")
            else execute(id, cmd, action, frame)
        }
    }
    private fun execute(id: String, wire: JSONObject, a: Action, f: Snapshot) {
        val root = foreground()
        if (root == null || secure(root) || now()-f.time > 25) { ack(id,false,"stale_target"); return }
        val latest = frames.values.lastOrNull()
        if (latest == null || latest.realW != f.realW || latest.realH != f.realH) { ack(id,false,"stale_target"); return }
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
                "press" -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
            // A global Home action would leave the bound target; refuse.
            ack(id,false,"unsupported_android_key"); return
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
        if (hit == null) { ack(id,false,"no_accessible_target"); return }
        var current: AccessibilityNodeInfo? = root
        for (i in hit.path) current = current?.getChild(i)
        val bounds = Rect(); current?.getBoundsInScreen(bounds)
        if (current == null || current.isPassword || !current.isVisibleToUser || !current.isEnabled ||
            current.packageName?.toString() != target || current.viewIdResourceName.orEmpty() != hit.id ||
            title(current) != hit.title || bounds != hit.bounds) { ack(id,false,"stale_target"); return }
        val end = when (a.verb) {
            "drag" -> point(a.args[2],a.args[3])
            "scroll" -> point((a.args[0].toLong()-a.args[2]).coerceIn(0L,(f.width-1).toLong()).toInt(),
                (a.args[1].toLong()-a.args[3]).coerceIn(0L,(f.height-1).toLong()).toInt())
            else -> start
        } ?: run { ack(id,false,"invalid_target"); return }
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
    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean =
        node.isEditable && node.isEnabled && !node.isPassword &&
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)
            })
}
