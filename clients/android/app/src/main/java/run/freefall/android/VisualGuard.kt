package run.freefall.android

import kotlin.math.abs

/** Compare a small normalized image region around a planned touch point. */
object VisualGuard {
    const val EDGE = 160
    fun unchanged(old: ByteArray, fresh: ByteArray, x: Int, y: Int, width: Int, height: Int): Boolean {
        if (old.size != EDGE*EDGE || fresh.size != old.size || width <= 0 || height <= 0 ||
            x !in 0 until width || y !in 0 until height) return false
        val cx = (x.toLong()*EDGE/width).toInt()
        val cy = (y.toLong()*EDGE/height).toInt()
        for (row in maxOf(0,cy-5)..minOf(EDGE-1,cy+5)) {
            for (col in maxOf(0,cx-5)..minOf(EDGE-1,cx+5)) {
                val index = row*EDGE+col
                if (abs((old[index].toInt() and 255)-(fresh[index].toInt() and 255)) > 10) return false
            }
        }
        return true
    }
}
