package run.freefall.android

import java.net.URI

object Endpoint {
    fun validate(endpoint: String, token: String): String? {
        val uri = try { URI(endpoint) } catch (_: Exception) { return "Invalid Brain URL" }
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath != "/v1/session") return "Use a Brain URL ending in /v1/session without credentials or query"
        val local = uri.host == "127.0.0.1"
        if (uri.scheme != "wss" && !(local && uri.scheme == "ws")) return "Remote Brain requires wss:// with a trusted TLS certificate"
        if ((!local || token.isNotEmpty()) && (token.length !in 32..256 || token.any { it.code !in 33..126 }))
            return "Enter a 32–256 character session token (no whitespace)"
        return null
    }
}
