package dadb

import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * adbd before Android 7 (e.g. Mi TV 4A) accepts at most 4 KB per message and verifies every
 * message's payload checksum, closing the whole connection on a mismatch. Newer adbd skips the
 * checksum, so these bugs never show up on a modern device or the emulator.
 */
class OldAdbdCompatTest {

    private class Message(val command: Int, val length: Int, val checksum: Int, val magic: Int, val payload: ByteArray)

    /** Parses what we sent the way old adbd does, failing on anything it would reject. */
    private fun parseLikeOldAdbd(wire: Buffer, maxPayload: Int): List<Message> {
        val messages = mutableListOf<Message>()
        while (!wire.exhausted()) {
            val command = wire.readIntLe()
            wire.readIntLe() // arg0
            wire.readIntLe() // arg1
            val length = wire.readIntLe()
            val checksum = wire.readIntLe()
            val magic = wire.readIntLe()
            assertEquals("magic", command xor -1, magic)
            assertTrue("payload $length exceeds $maxPayload", length <= maxPayload)
            val payload = wire.readByteArray(length.toLong())
            assertEquals("checksum", payload.sumOf { it.toUByte().toInt() }, checksum)
            messages += Message(command, length, checksum, magic, payload)
        }
        return messages
    }

    @Test
    fun streamWritesAreValidForOldAdbd() {
        val maxPayload = 4096
        val wire = Buffer()
        val writer = AdbWriter(wire)
        val queue = AdbMessageQueue(AdbReader(Buffer()))
        queue.startListening(1)
        val stream = AdbStreamImpl(queue, writer, maxPayload, 1, 2)

        val random = Random(42)
        // Small write, a write that spans several messages, a write that leaves stale bytes behind
        // in the reused payload buffer, and one large enough for okio to emit complete segments.
        val chunks = listOf(100, 4096 + 300, 50, 20_000).map { random.nextBytes(it) }
        chunks.forEach { chunk ->
            stream.sink.write(chunk)
            stream.sink.flush()
        }

        val messages = parseLikeOldAdbd(wire, maxPayload)
        assertTrue(messages.all { it.command == Constants.CMD_WRTE })
        val received = messages.fold(ByteArray(0)) { acc, m -> acc + m.payload }
        assertArrayEquals(chunks.fold(ByteArray(0)) { acc, c -> acc + c }, received)
    }

    @Test
    fun checksumCoversOnlyTheSentSlice() {
        val stale = ByteArray(4096) { 0x7F }
        "ok".toByteArray().copyInto(stale)
        val wire = Buffer()
        AdbWriter(wire).writeWrite(1, 2, stale, 0, 2)
        val message = parseLikeOldAdbd(wire, 4096).single()
        assertEquals("ok", String(message.payload))
    }
}
