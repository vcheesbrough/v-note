package link.desync.sovereignnotes.api.version

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// A WebSocket dialled on the negotiated version's route (#404).
//
// The caller gets its socket at once, as from OkHttp, and may send on it at
// once. Behind it:
//
// - with a version already negotiated, the real socket is opened before
//   [start] returns — exactly what happened before versions;
// - with none, the handshake runs first on [executor], since the caller is
//   usually the main thread;
// - an upgrade refused with the version-not-served error handshakes again and
//   dials the newly selected version's route, once. What was sent meanwhile
//   is kept and goes out on the socket that opens.
//
// [listener] is always handed this socket, never the one behind it.
internal class NegotiatedWebSocket(
    private val connection: ApiConnection,
    private val executor: Executor,
    private val request: (VersionedTransport) -> Request,
    private val open: (Request, WebSocketListener) -> WebSocket,
    private val listener: WebSocketListener,
    // What [request] answers before anything was dialled.
    private val unopened: Request,
) : WebSocket {
    private val lock = Any()

    // All guarded by [lock].
    private var socket: WebSocket? = null
    private var isOpen = false
    private val unsent = ArrayList<Any>()
    private var closing: Pair<Int, String?>? = null
    private var cancelled = false

    fun start(): NegotiatedWebSocket {
        val negotiated = connection.negotiatedOrNull()
        if (negotiated != null) dial(negotiated, mayRenegotiate = true) else negotiateAndDial(refused = null)
        return this
    }

    // The handshake blocks, so it runs on [executor]; then the dial.
    private fun negotiateAndDial(refused: VersionedTransport?) {
        val work =
            Runnable {
                val transport =
                    try {
                        if (refused == null) connection.transport() else connection.renegotiate(refused)
                    } catch (unreachable: IOException) {
                        listener.onFailure(this, unreachable, null)
                        null
                    } catch (unusable: IllegalStateException) {
                        // No version in common, or the handshake answered an error.
                        listener.onFailure(this, unusable, null)
                        null
                    }
                if (transport != null) dial(transport, mayRenegotiate = refused == null)
            }
        try {
            executor.execute(work)
        } catch (shutDown: RejectedExecutionException) {
            listener.onFailure(this, IOException("The connection was shut down", shutDown), null)
        }
    }

    private fun dial(
        transport: VersionedTransport,
        mayRenegotiate: Boolean,
    ) {
        val relay = Relay(transport, mayRenegotiate)
        val abandoned =
            synchronized(lock) {
                if (cancelled || closing != null) {
                    true
                } else {
                    socket = open(request(transport), relay)
                    false
                }
            }
        // Closed or cancelled while the handshake ran: nothing was opened, and
        // the caller is told what OkHttp would have told it.
        if (abandoned) {
            val closed = synchronized(lock) { closing }
            if (closed != null) {
                listener.onClosed(this, closed.first, closed.second.orEmpty())
            } else {
                listener.onFailure(this, IOException("Canceled"), null)
            }
        }
    }

    // The real socket's events, passed on as this socket's.
    private inner class Relay(
        private val transport: VersionedTransport,
        private val mayRenegotiate: Boolean,
    ) : WebSocketListener() {
        override fun onOpen(
            webSocket: WebSocket,
            response: Response,
        ) {
            synchronized(lock) {
                unsent.forEach { message ->
                    when (message) {
                        is String -> webSocket.send(message)
                        is ByteString -> webSocket.send(message)
                    }
                }
                unsent.clear()
                isOpen = true
            }
            listener.onOpen(this@NegotiatedWebSocket, response)
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) = listener.onMessage(this@NegotiatedWebSocket, text)

        override fun onMessage(
            webSocket: WebSocket,
            bytes: ByteString,
        ) = listener.onMessage(this@NegotiatedWebSocket, bytes)

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) = listener.onClosing(this@NegotiatedWebSocket, code, reason)

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) = listener.onClosed(this@NegotiatedWebSocket, code, reason)

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) {
            // A refused upgrade's body cannot be read here, so the status
            // stands for the version-not-served error by itself.
            val versionNotServed = response != null && isVersionNotServed(response.code, null)
            when {
                versionNotServed && mayRenegotiate -> negotiateAndDial(refused = transport)
                // Refused again: the incompatible-version error, as a REST
                // call reports it, and not the 426 it arrived as.
                versionNotServed -> listener.onFailure(this@NegotiatedWebSocket, connection.refusedAgain(transport), null)
                else -> listener.onFailure(this@NegotiatedWebSocket, t, response)
            }
        }
    }

    override fun request(): Request = synchronized(lock) { socket }?.request() ?: unopened

    override fun queueSize(): Long = synchronized(lock) { socket }?.queueSize() ?: 0L

    override fun send(text: String): Boolean = sendOrKeep(text) { it.send(text) }

    override fun send(bytes: ByteString): Boolean = sendOrKeep(bytes) { it.send(bytes) }

    private fun sendOrKeep(
        message: Any,
        send: (WebSocket) -> Boolean,
    ): Boolean =
        synchronized(lock) {
            val opened = socket.takeIf { isOpen }
            when {
                cancelled || closing != null -> false
                opened != null -> send(opened)
                else -> unsent.add(message)
            }
        }

    override fun close(
        code: Int,
        reason: String?,
    ): Boolean {
        val dialled =
            synchronized(lock) {
                if (cancelled || closing != null) return false
                closing = code to reason
                socket
            }
        // Nothing dialled yet: [dial] sees `closing` and reports the close.
        return dialled?.close(code, reason) ?: true
    }

    override fun cancel() {
        val dialled =
            synchronized(lock) {
                cancelled = true
                socket
            }
        dialled?.cancel()
    }
}
