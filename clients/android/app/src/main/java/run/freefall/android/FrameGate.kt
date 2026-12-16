package run.freefall.android

object FrameGate {
    /** Detect material luminance changes; accessibility changes are compared separately. */
    fun changed(previous: ByteArray?, current: ByteArray): Boolean {
        if (previous == null || previous.size != current.size || current.isEmpty()) return true
        var changed = 0
        for (i in current.indices) {
            if (kotlin.math.abs((previous[i].toInt() and 255)-(current[i].toInt() and 255)) > 12) {
                if (++changed >= maxOf(1,current.size/200)) return true
            }
        }
        return false
    }
}

object RiskWords {
    private val pattern = Regex("(?i)\\b(send|submit|pay|purchase|buy|delete|remove|transfer|publish|post|confirm|checkout|password|permission|install|uninstall|share)\\b|发送|支付|购买|删除|转账|发布|提交|确认|密码|授权|安装|卸载|共享")
    fun matches(text: String) = pattern.containsMatchIn(text)
}
