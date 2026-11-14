/*
 * Copyright (c) 2021 mobile.dev inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package dadb

import org.jetbrains.annotations.TestOnly
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.jvm.Throws


internal class DadbImpl @Throws(IllegalArgumentException::class) constructor(
        private val host: String,
        private val port: Int,
        private val keyPair: AdbKeyPair? = null,
        private val connectTimeout: Int = 0,
        private val socketTimeout: Int = 0,
        private val keepAlive: Boolean = false,
        // TVLink patch: read timeout for the handshake until the device asks its user to allow the
        // key, so an unresponsive adbd fails fast instead of waiting [socketTimeout].
        private val handshakeTimeout: Int = 0,
        private val onAwaitingApproval: () -> Unit = {},
        // Internal-only: tests inject a short write timeout. Not exposed on the public Dadb.create API.
        private val writeTimeoutMillis: Long = AdbConnection.WRITE_TIMEOUT_MILLIS,
) : Dadb {

    init {

        if (port < 0) {
            throw IllegalArgumentException("port must be >= 0")
        }

        if (connectTimeout < 0) {
            throw IllegalArgumentException("connectTimeout must be >= 0")
        }

        if (socketTimeout < 0) {
            throw IllegalArgumentException("socketTimeout must be >= 0")
        }

        if (writeTimeoutMillis < 0) {
            throw IllegalArgumentException("writeTimeoutMillis must be >= 0")
        }

    }


    private var connection: Pair<AdbConnection, Socket>? = null

    // TVLink patch: once closed, never reconnect. Upstream reopens a fresh connection on the next
    // call after close(), so any thread still holding this Dadb silently re-attached to the device.
    @Volatile
    private var closed = false

    // TVLink patch: the socket of a connection still being set up, so close() can abort it.
    // Upstream close() only closes an established connection; a handshake in progress kept going
    // (and on old adbd kept the device busy) until its own timeout.
    @Volatile
    private var pendingSocket: Socket? = null

    override fun open(destination: String) = connection().open(destination)

    override fun supportsFeature(feature: String): Boolean {
        return connection().supportsFeature(feature)
    }

    override fun close() {
        if (!closed) AdbTrace.log("close $host:$port")
        closed = true
        pendingSocket?.let { runCatching { it.close() } }
        connection?.first?.close()
    }
    override fun toString() = "$host:$port"

    @TestOnly
    fun closeConnection() {
        connection?.second?.close()
    }

    @Synchronized
    private fun connection(): AdbConnection {
        if (closed) throw AdbConnectionClosedException("Dadb is closed")
        var connection = connection
        if (connection == null || connection.second.isClosed) {
            connection = newConnection()
            if (closed) {
                // close() ran while this connection was being set up.
                connection.first.close()
                throw AdbConnectionClosedException("Dadb is closed")
            }
            this.connection = connection
        }
        return connection.first
    }

    private fun newConnection(): Pair<AdbConnection, Socket> {
        val socketAddress = InetSocketAddress(host, port)
        val socket = Socket()
        pendingSocket = socket
        try {
            if (closed) throw AdbConnectionClosedException("Dadb is closed") // close() raced the line above
            return setUp(socket, socketAddress)
        } finally {
            pendingSocket = null
        }
    }

    private fun setUp(socket: Socket, socketAddress: InetSocketAddress): Pair<AdbConnection, Socket> {
        socket.soTimeout = if (handshakeTimeout > 0) handshakeTimeout else socketTimeout
        val start = System.nanoTime()
        AdbTrace.log("tcp connect $host:$port (handshake timeout ${socket.soTimeout}ms)")
        try {
            socket.connect(socketAddress, connectTimeout)
            AdbTrace.log("tcp connected in ${(System.nanoTime() - start) / 1_000_000}ms, local port ${socket.localPort}")
        } catch (e: IOException) {
            AdbTrace.log("tcp connect failed after ${(System.nanoTime() - start) / 1_000_000}ms: $e")
            // A failed TCP connect (refused / unreachable / connect timeout) means nothing was
            // established. Surface it as a typed AdbException, not a raw java.net exception.
            throw AdbConnectException("Failed to connect to $host:$port", e)
        }
        if (keepAlive) {
            socket.keepAlive = true
        }
        val adbConnection = try {
            AdbConnection.connect(socket, keyPair, writeTimeoutMillis) {
                socket.soTimeout = socketTimeout // a person may take a while to tap "allow"
                onAwaitingApproval()
            }
        } catch (e: Exception) {
            AdbTrace.log("handshake failed after ${(System.nanoTime() - start) / 1_000_000}ms: $e")
            runCatching { socket.close() }
            throw e
        }
        socket.soTimeout = socketTimeout
        return adbConnection to socket
    }
}
