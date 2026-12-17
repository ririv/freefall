package run.freefall.android

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DecisionTest {
    @Test fun strictTypedAnswers() {
        assertEquals(.75,DecisionWire.parse("""{"answers":[{"name":"risk","type":"score","score":3}]}""",
            "decisions",DecisionQuestion.RISK),0.0)
        assertEquals(.98,DecisionWire.parse("""{"answers":[{"name":"step_done","type":"predicate","probability":0.98}]}""",
            "decisions",DecisionQuestion.DONE),0.0)
        for (bad in listOf("""{"answers":[]}""",
            """{"answers":[{"name":"risk","type":"score","score":5}]}""",
            """{"answers":[{"name":"risk","type":"score","score":"0"}]}""",
            """{"answers":[{"name":"risk","type":"refusal"}]}""")) {
            assertTrue(runCatching { DecisionWire.parse(bad,"decisions",DecisionQuestion.RISK) }.isFailure)
        }
        assertTrue(DecisionPolicy.askRisk(null))
        assertTrue(DecisionPolicy.askRisk(Double.NaN))
        assertFalse(DecisionPolicy.askRisk(0.0))
        assertTrue(DecisionPolicy.earlyDone(.8))
        assertFalse(DecisionPolicy.earlyDone(.79))
        assertTrue(DecisionPolicy.replan(.6))
    }
    @Test fun nativeWireAndConcurrentPlanner() {
        val planner = MockWebServer(); val decider = MockWebServer()
        planner.enqueue(MockResponse().setBody(JSONObject().put("choices",JSONArray().put(JSONObject().put("message",
            JSONObject().put("content","""{"line":"press #1","risky":false}""")))).toString())
            .setBodyDelay(900,TimeUnit.MILLISECONDS))
        decider.enqueue(MockResponse().setBody("""{"answers":[{"name":"step_done","type":"predicate","probability":0.15}]}"""))
        planner.start(); decider.start()
        val http = OkHttpClient()
        val brain = DirectBrain(DirectConfig(planner.url("/v1").toString(),"planner-key","vision","",false,
            DeciderConfig("decisions",decider.url("/v1").toString(),"decision-key","gpt-6-luna")),http)
        try {
            val done = CountDownLatch(2); val decisionDone = CountDownLatch(1)
            val p = AtomicReference<PlanStep>(); val d = AtomicReference<Double>()
            brain.plan("test",setOf("sample.app"),"sample.app",100,100,byteArrayOf(1),JSONArray(),emptyList()) {
                p.set(it.getOrNull()); done.countDown()
            }
            brain.decide(DecisionQuestion.DONE,"test",byteArrayOf(1)) { d.set(it.getOrNull()); decisionDone.countDown(); done.countDown() }
            assertTrue(decisionDone.await(10,TimeUnit.SECONDS))
            assertTrue(done.await(10,TimeUnit.SECONDS))
            assertEquals(PlanStep("press #1",false),p.get())
            assertEquals(.15,d.get(),0.0)
            val decision = decider.takeRequest(2,TimeUnit.SECONDS)!!
            assertEquals("/v1/decisions",decision.path)
            assertEquals("Bearer decision-key",decision.getHeader("Authorization"))
            val body = JSONObject(decision.body.readUtf8())
            assertEquals("gpt-6-luna",body.getString("model"))
            assertEquals("step_done",body.getJSONArray("questions").getJSONObject(0).getString("name"))
            assertEquals("input_image",body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1).getString("type"))
            val planned = planner.takeRequest(2,TimeUnit.SECONDS)!!
            assertEquals("Bearer planner-key",planned.getHeader("Authorization"))
        } finally {
            brain.close(); planner.shutdown(); decider.shutdown()
            http.dispatcher.executorService.shutdownNow(); http.connectionPool.evictAll()
        }
    }
    @Test fun portableJsonAnswer() {
        val payload = JSONObject().put("choices",JSONArray().put(JSONObject().put("message",
            JSONObject().put("content","""{"answers":[{"name":"needs_replan","type":"predicate","probability":0.8}]}"""))))
        assertEquals(.8,DecisionWire.parse(payload.toString(),"structured",DecisionQuestion.REPLAN),0.0)
        val cfg = DeciderConfig("structured","https://api.example.com/v1","key","fast")
        assertNull(cfg.validation())
        assertNotNull(DeciderConfig("structured","http://example.com/v1","key","fast").validation())
    }
}
