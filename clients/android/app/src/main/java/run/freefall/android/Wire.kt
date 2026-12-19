package run.freefall.android

object Wire {
    fun media(kind: Int, seconds: Double, sequence: Int, payload: ByteArray): ByteArray {
        require(kind in 1..3 && seconds.isFinite() && seconds >= 0 && sequence >= 0)
        return requireNotNull(NativeCore.media(kind, seconds, sequence, payload)) { "Invalid media frame" }
    }
}

data class Action(val verb: String, val args: List<Int> = emptyList(), val text: String? = null, val element: Int? = null)
object Lines {
    private val ints = Regex("-?\\d+")
    private fun unquote(s: String): String? {
        if (s.length < 2 || s.first() != '"' || s.last() != '"') return null
        val b = StringBuilder()
        var i = 1
        while (i < s.lastIndex) {
            val c = s[i++]
            if (c == '"') return null
            if (c != '\\') { b.append(c); continue }
            if (i >= s.lastIndex) return null
            when (val escaped = s[i++]) {
                '\\', '"' -> b.append(escaped)
                'n' -> b.append('\n')
                't' -> b.append('\t')
                else -> return null
            }
        }
        return b.toString()
    }
    fun parse(line: String): Action? {
        // The common grammar is necessary, but Android keeps its stricter capability subset.
        if (!NativeCore.accepts(line.toByteArray(Charsets.UTF_8))) return null
        val s = line.trim()
        val verb = s.substringBefore(' ')
        val tail = s.substringAfter(' ', "").trim()
        if (verb in setOf("say", "done", "note", "open")) return unquote(tail)?.let { Action(verb, text = it) }
        if (verb == "type") {
            if (tail.startsWith("#")) {
                val n = tail.substringBefore(' ').drop(1).toIntOrNull() ?: return null
                return unquote(tail.substringAfter(' ', ""))?.takeIf { n > 0 && it.length <= 2000 }?.let { Action(verb, text = it, element = n) }
            }
            return unquote(tail)?.takeIf { it.length <= 2000 }?.let { Action(verb, text = it) }
        }
        if (verb in setOf("press", "focus")) {
            if (tail.startsWith("#")) return tail.drop(1).toIntOrNull()?.takeIf { it > 0 }?.let { Action(verb, element = it) }
            if (verb == "press" && tail in setOf("escape", "home")) return Action(verb, text = tail)
            return null
        }
        val parts = tail.split(Regex("\\s+"))
        val count = when (verb) { "click", "double", "move" -> 2; "drag", "scroll", "inspect" -> 4; "wait" -> 1; else -> return null }
        if (parts.size != count && !(verb == "click" && parts.size == 3 && parts[2] == "left")) return null
        val selected = parts.take(count)
        if (selected.any { !ints.matches(it) }) return null
        val nums = selected.map { it.toIntOrNull() ?: return null }
        if (verb == "wait" && nums[0] !in 0..10000) return null
        return Action(verb, nums)
    }
}

