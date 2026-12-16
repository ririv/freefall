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
    @Test fun strictParser() {
        assertEquals(Action("click", listOf(12, 30)), Lines.parse("click 12 30 left"))
        assertEquals(Action("type", text = "こんにちは", element = 2), Lines.parse("type #2 \"こんにちは\""))
        assertNull(Lines.parse("click 1 2 right"))
        assertNull(Lines.parse("press cmd+q"))
        assertNull(Lines.parse("wait 10001"))
        assertNull(Lines.parse("type \"a\" junk"))
        assertNull(Lines.parse("scroll 1 2 999999999999 0"))
    }
}
