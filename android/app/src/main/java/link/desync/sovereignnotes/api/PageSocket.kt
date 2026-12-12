package link.desync.sovereignnotes.api

import link.desync.sovereignnotes.api.codec.encodeCommitBatch
import link.desync.sovereignnotes.api.codec.encodeCommitTombstones
import link.desync.sovereignnotes.api.codec.encodeSetPaper
import link.desync.sovereignnotes.api.codec.encodeSubscribe
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.Stroke
import okhttp3.WebSocket

// Handle for sending client → server messages on an open page channel.
class PageSocket(
    private val webSocket: WebSocket,
) {
    fun subscribe(fromSeq: Long) {
        webSocket.send(encodeSubscribe(fromSeq))
    }

    fun commitBatch(
        clientBatchId: String,
        strokes: List<Stroke>,
    ) {
        webSocket.send(encodeCommitBatch(clientBatchId, strokes))
    }

    fun setPaper(
        clientMutationId: String,
        paper: Paper,
    ) {
        webSocket.send(encodeSetPaper(clientMutationId, paper))
    }

    fun commitTombstones(
        clientMutationId: String,
        strokeIds: List<String>,
    ) {
        webSocket.send(encodeCommitTombstones(clientMutationId, strokeIds))
    }

    fun close() {
        webSocket.close(1000, "page closed")
    }
}
