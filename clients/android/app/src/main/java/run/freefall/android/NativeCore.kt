package run.freefall.android

/** JNI adapter to the original Freefall shared Rust client core. */
internal object NativeCore {
    init {
        val hostLibrary = System.getProperty("freefall.core.library")
        if (hostLibrary != null) System.load(hostLibrary)
        else System.loadLibrary("freefall_android")
    }
    external fun accepts(input: ByteArray): Boolean
    external fun brain(input: ByteArray): ByteArray?
    external fun wav(input: ByteArray): ByteArray?
    external fun media(kind: Int, ts: Double, seq: Int, payload: ByteArray): ByteArray?
}
