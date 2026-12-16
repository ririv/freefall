package run.freefall.android

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DirectApiTest {
    @Test fun plannerAndTranscriptionWire() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val plannerBody = AtomicReference<String>()
        val authorization = AtomicReference<String>()
        val audioBody = AtomicReference<ByteArray>()
        server.createContext("/v1/chat/completions") { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            plannerBody.set(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            val answer = JSONObject().put("choices",JSONArray().put(JSONObject().put("message",
                JSONObject().put("content",JSONObject().put("line","press #1").put("risky",false).toString())))).toString().toByteArray()
            exchange.sendResponseHeaders(200,answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.createContext("/v1/audio/transcriptions") { exchange ->
            audioBody.set(exchange.requestBody.readBytes())
            val answer = """{"text":"open search"}""".toByteArray()
            exchange.sendResponseHeaders(200,answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
        val http = OkHttpClient()
        // HTTP is used only by this in-process test fixture. UI config rejects HTTP.
        val brain = DirectBrain(DirectConfig("http://127.0.0.1:${server.address.port}/v1",
            "test-key","vision","whisper-1",false),http)
        try {
            val done = CountDownLatch(1)
            val result = AtomicReference<PlanStep>()
            brain.plan("search",setOf("example.app"),"example.app",100,200,
                byteArrayOf(1,2,3),JSONArray(),emptyList()) {
                result.set(it.getOrNull()); done.countDown()
            }
            assertTrue(done.await(10,TimeUnit.SECONDS))
            assertEquals(PlanStep("press #1",false),result.get())
            assertEquals("Bearer test-key",authorization.get())
            val request = JSONObject(plannerBody.get())
            assertEquals("vision",request.getString("model"))
            val image = request.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
            assertEquals("data:image/jpeg;base64,AQID",image.getJSONObject("image_url").getString("url"))
            val speech = AtomicReference<String>()
            val speechDone = CountDownLatch(1)
            brain.transcribe(byteArrayOf(1,2,3,4)) { speech.set(it.getOrNull()); speechDone.countDown() }
            assertTrue(speechDone.await(10,TimeUnit.SECONDS))
            assertEquals("open search",speech.get())
            val multipart = audioBody.get().toString(Charsets.ISO_8859_1)
            assertTrue(multipart.contains("whisper-1")); assertTrue(multipart.contains("RIFF"))
        } finally {
            brain.close()
            server.stop(0)
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
        }
    }
}
