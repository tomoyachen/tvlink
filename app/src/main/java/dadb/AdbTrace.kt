package dadb

/**
 * TVLink addition (not in upstream dadb): an optional sink for tracing connection setup, so the
 * app can record exactly which handshake step a TV stops answering at.
 */
object AdbTrace {
    @Volatile
    var sink: ((String) -> Unit)? = null

    internal fun log(message: String) {
        sink?.invoke(message)
    }
}
