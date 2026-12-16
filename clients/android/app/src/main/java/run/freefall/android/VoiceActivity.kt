package run.freefall.android

import kotlin.math.abs

/** Lightweight energy-based endpoint detector for 24 kHz mono PCM16, not a neural VAD. */
class VoiceActivity {
    private var noise = 100.0
    private var voicedSamples = 0
    private var quietSamples = 0
    var heardSpeech = false
        private set
    fun accept(data: ByteArray, length: Int): Boolean {
        val count = length.coerceAtMost(data.size)/2
        if (count == 0) return false
        var sum = 0L
        for (i in 0 until count) {
            val n = i*2
            val sample = ((data[n].toInt() and 255) or (data[n+1].toInt() shl 8)).toShort().toInt()
            sum += abs(sample)
        }
        val energy = sum.toDouble()/count
        val voiced = energy > maxOf(250.0,noise*3)
        if (voiced) {
            voicedSamples += count
            quietSamples = 0
            if (voicedSamples >= 3600) heardSpeech = true
        } else {
            if (!heardSpeech) { voicedSamples = 0; noise = (noise*.95+energy*.05).coerceIn(30.0,300.0) }
            quietSamples += count
        }
        return heardSpeech && quietSamples >= 28800 // 1.2 seconds after speech
    }
}
