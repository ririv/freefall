package run.freefall.android

import java.net.URI
import org.json.JSONObject

class DeciderConfig(val protocol: String, val base: String, val key: String, val model: String) {
    fun validation(): String? {
        if (protocol !in setOf("decisions","structured")) return "Unknown decider protocol"
        val uri = try { URI(base) } catch (_: Exception) { return "Invalid decider URL" }
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.port > 65535) return "Decider requires HTTPS without URL credentials"
        if (key.isBlank() || key.length > 4096 || key.any { it.code !in 33..126 }) return "Enter a valid decider API key"
        if (model.isBlank() || model.length > 200) return "Enter a decider model ID"
        return null
    }
}

/** Native Decisions and portable chat JSON share strict, typed answers. */
object DecisionWire {
    fun body(config: DeciderConfig, question: DecisionQuestion, context: String, jpeg: ByteArray?): JSONObject =
        RustBrain.objectCall("op" to "decision_body","protocol" to config.protocol,"model" to config.model,
            "question" to question.wireName,"context" to context,"image" to RustBrain.image(jpeg))
    fun parse(raw: String, protocol: String, question: DecisionQuestion): Double =
        (RustBrain.call("op" to "decision_parse","raw" to raw,"protocol" to protocol,
            "question" to question.wireName) as Number).toDouble()
}
