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

class DirectApiTest {
    @Test fun plannerAndTranscriptionWire() {
        val server = MockWebServer()
        val answer = JSONObject().put("choices",JSONArray().put(JSONObject().put("message",
            JSONObject().put("content",JSONObject().put("line","press #1").put("risky",false).toString())))).toString()
        server.enqueue(MockResponse().setBody(answer))
        server.enqueue(MockResponse().setBody("""{"text":"open search"}"""))
        server.start()
        val http = OkHttpClient()
        // HTTP is used only by this in-process test fixture. UI config rejects HTTP.
        val brain = DirectBrain(DirectConfig(server.url("/v1").toString(),"test-key","vision","whisper-1",false),http)
        try {
            val done = CountDownLatch(1)
            val result = AtomicReference<PlanStep>()
            brain.plan("search",setOf("example.app"),"example.app",100,200,
                byteArrayOf(1,2,3),JSONArray(),emptyList()) {
                result.set(it.getOrNull()); done.countDown()
            }
            assertTrue(done.await(10,TimeUnit.SECONDS))
            assertEquals(PlanStep("press #1",false),result.get())
            val planned = server.takeRequest(2,TimeUnit.SECONDS)!!
            assertEquals("/v1/chat/completions",planned.path)
            assertEquals("Bearer test-key",planned.getHeader("Authorization"))
            val request = JSONObject(planned.body.readUtf8())
            assertEquals("vision",request.getString("model"))
            val image = request.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
            assertEquals("data:image/jpeg;base64,AQID",image.getJSONObject("image_url").getString("url"))
            val speech = AtomicReference<String>()
            val speechDone = CountDownLatch(1)
            brain.transcribe(byteArrayOf(1,2,3,4)) { speech.set(it.getOrNull()); speechDone.countDown() }
            assertTrue(speechDone.await(10,TimeUnit.SECONDS))
            assertEquals("open search",speech.get())
            val uploaded = server.takeRequest(2,TimeUnit.SECONDS)!!
            assertEquals("/v1/audio/transcriptions",uploaded.path)
            val multipart = uploaded.body.readString(Charsets.ISO_8859_1)
            assertTrue(multipart.contains("whisper-1")); assertTrue(multipart.contains("RIFF"))
        } finally {
            brain.close()
            server.shutdown()
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
        }
    }
}
