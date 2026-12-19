package run.freefall.android

import org.json.JSONObject
import org.json.JSONArray
import java.util.Base64

/** Only the platform bridge: Rust owns model formats and the task reducer. */
internal object RustBrain {
    fun json(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
        pairs.forEach { (key,value) -> put(key,value ?: JSONObject.NULL) }
    }
    fun call(vararg pairs: Pair<String, Any?>): Any {
        val response = requireNotNull(NativeCore.brain(json(*pairs).toString().toByteArray(Charsets.UTF_8)))
        val result = JSONObject(response.toString(Charsets.UTF_8))
        check(result.getBoolean("ok")) { result.optString("error","Rust Brain failed") }
        return result.get("value")
    }
    fun objectCall(vararg pairs: Pair<String, Any?>) = call(*pairs) as JSONObject
    fun image(jpeg: ByteArray?) = jpeg?.let { "data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(it) }
}

/** All calls happen on the Android service's serialized main thread. */
internal class RustTask(task: String, remote: Boolean, drive: Boolean, after: Int) {
    private var state = JSONObject()
    init { event("reset","task" to task,"remote" to remote,"drive" to drive,"after" to after) }
    fun event(kind: String,vararg fields: Pair<String, Any?>): JSONObject {
        val reply = RustBrain.objectCall("op" to "session","state" to state,
            "event" to RustBrain.json("kind" to kind,*fields))
        state = reply.getJSONObject("state")
        return reply.getJSONObject("result")
    }
    val turns: Int get() = state.getInt("turns")
    val history: List<String> get() = state.getJSONArray("history").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
}
