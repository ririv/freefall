package run.freefall.android

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DirectTest {
    @Test fun urlValidation() {
        fun config(url: String) = DirectConfig(url,"key","vision","whisper-1",false)
        assertNull(config("https://api.example.com/v1").validation())
        assertNotNull(config("http://api.example.com/v1").validation())
        assertNotNull(config("https://user:pass@api.example.com/v1").validation())
        assertNotNull(config("https://api.example.com/v1?secret=x").validation())
    }
    @Test fun wavHeader() {
        val bytes = Wave.pcm16(byteArrayOf(1,2,3,4))
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF",String(bytes.copyOfRange(0,4)))
        assertEquals(40,b.getInt(4))
        assertEquals(24000,b.getInt(24))
        assertEquals(4,b.getInt(40))
        assertArrayEquals(byteArrayOf(1,2,3,4),bytes.copyOfRange(44,48))
    }
    @Test fun changeGate() {
        val old = ByteArray(25600)
        val same = old.copyOf()
        assertFalse(FrameGate.changed(old,same))
        same.fill(50,0,200)
        assertTrue(FrameGate.changed(old,same))
        assertTrue(FrameGate.changed(null,same))
    }
    @Test fun voiceEndpoint() {
        val detector = VoiceActivity()
        val silence = ByteArray(2400)
        val voice = ByteArray(2400) { if (it % 2 == 0) 0 else 8 }
        repeat(4) { assertFalse(detector.accept(voice,voice.size)) }
        assertTrue(detector.heardSpeech)
        repeat(23) { assertFalse(detector.accept(silence,silence.size)) }
        assertTrue(detector.accept(silence,silence.size))
    }
    @Test fun riskWords() {
        assertTrue(RiskWords.matches("Send message"))
        assertTrue(RiskWords.matches("删除"))
        assertFalse(RiskWords.matches("Search"))
    }
}
