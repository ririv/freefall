package run.freefall.android

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class WireTest {
    @Test fun binaryHeader() {
        val input = byteArrayOf(8, 9)
        val out = ByteBuffer.wrap(Wire.media(1, 1.5, 7, input))
        assertEquals(1, out.get().toInt())
        assertEquals(1.5, out.double, 0.0)
        assertEquals(7, out.int)
        assertEquals(8, out.get().toInt())
    }
    @Test fun nativeBoundary() {
        assertTrue(NativeCore.accepts("type #2 \"你好\"".toByteArray()))
        assertFalse(NativeCore.accepts("click 1 2 right".toByteArray()))
        assertFalse(NativeCore.accepts(byteArrayOf(0xff.toByte())))
        assertArrayEquals(byteArrayOf(2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            Wire.media(2, 0.0, 0, byteArrayOf()))
        assertNull(NativeCore.media(4, 0.0, 0, byteArrayOf()))
    }
    @Test fun remoteEndpoints() {
        val token = "a".repeat(32)
        assertNull(Endpoint.validate("wss://example.org/v1/session", token))
        assertNull(Endpoint.validate("ws://127.0.0.1:8765/v1/session", ""))
        assertNotNull(Endpoint.validate("ws://example.org/v1/session", token))
        assertNotNull(Endpoint.validate("wss://example.org/v1/session", ""))
        assertNotNull(Endpoint.validate("wss://example.org/v1/session?token=secret", token))
        assertNotNull(Endpoint.validate("wss://user@example.org/v1/session", token))
        assertNotNull(Endpoint.validate("wss://example.org/v1/session", "a".repeat(31)))
    }
    @Test fun visualStaleness() {
        val a = ByteArray(VisualGuard.EDGE*VisualGuard.EDGE)
        val b = a.copyOf()
        assertTrue(VisualGuard.unchanged(a,b,50,50,100,100))
        b[80*VisualGuard.EDGE+80] = 50
        assertFalse(VisualGuard.unchanged(a,b,50,50,100,100))
        assertTrue(VisualGuard.unchanged(a,b,10,10,100,100))
        assertFalse(VisualGuard.unchanged(a,b,-1,0,100,100))
    }
    @Test fun strictParser() {
        assertEquals(Action("click", listOf(12, 30)), Lines.parse("click 12 30 left"))
        assertEquals(Action("type", text = "こんにちは", element = 2), Lines.parse("type #2 \"こんにちは\""))
        assertEquals(Action("open", text="com.android.chrome"), Lines.parse("open \"com.android.chrome\""))
        assertNull(Lines.parse("click 1 2 right"))
        assertNull(Lines.parse("press cmd+q"))
        assertNull(Lines.parse("wait 10001"))
        assertNull(Lines.parse("type \"a\" junk"))
        assertNull(Lines.parse("scroll 1 2 999999999999 0"))
    }
}

