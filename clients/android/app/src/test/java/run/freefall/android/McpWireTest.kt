package run.freefall.android

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class McpWireTest {
    @Test fun toolAllowlistAndRealtime() {
        val tools = JSONArray("""[{"name":"read","inputSchema":{"type":"object"}},{"name":"delete","inputSchema":{}}]""")
        val approved = RustBrain.call("op" to "mcp_catalog","allowed_tools" to JSONArray(listOf("read")),"tools" to tools) as JSONArray
        assertEquals(1,approved.length())
        val raw = """{"choices":[{"message":{"content":"{\"tool\":{\"name\":\"read\",\"arguments\":{}},\"risky\":false}"}}]}"""
        val step = RustBrain.objectCall("op" to "plan_parse","raw" to raw,"tools" to approved)
        assertTrue(step.getBoolean("risky"))
        val task = RustTask("query",false,true,0)
        task.event("begin","seq" to 1)
        task.event("plan","seq" to 1,"step" to step)
        assertTrue(task.event("poll","seq" to 1).getBoolean("confirm"))
        task.event("ack","seq" to 1,"ok" to true,"after" to 1,"output" to "test result")
        assertTrue(task.history.last().contains("test result"))
        val live = RustBrain.objectCall("op" to "live_event","kind" to "session","model" to "gpt-4o-mini-transcribe")
        assertEquals(0,live.getJSONObject("session").getJSONArray("tools").length())
    }
}
