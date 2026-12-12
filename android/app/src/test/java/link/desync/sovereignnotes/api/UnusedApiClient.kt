package link.desync.sovereignnotes.api

import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PageSummary
import okhttp3.WebSocket

// The baseline every fake narrows: a call nobody overrode is a test bug.
internal object UnusedApiClient : ApiClient {
    override val baseUrl: String get() = error("unused")

    override suspend fun checkHealth(): Result<Unit> = error("unused")

    override suspend fun fetchMe(accessToken: String?): Result<MeProfile> = error("unused")

    override suspend fun listPages(): Result<List<PageSummary>> = error("unused")

    override suspend fun createPage(
        title: String?,
        paper: Paper,
        id: String?,
    ): Result<PageSummary> = error("unused")

    override suspend fun deletePage(pageId: String): Result<Unit> = error("unused")

    override suspend fun listBin(): Result<List<PageSummary>> = error("unused")

    override suspend fun restorePage(pageId: String): Result<PageSummary> = error("unused")

    override suspend fun deletePagePermanently(pageId: String): Result<Unit> = error("unused")

    override suspend fun emptyBin(pageIds: List<String>): Result<List<String>> = error("unused")

    override suspend fun fetchThumbnail(url: String): Result<ByteArray> = error("unused")

    override suspend fun fetchDrawingSettings(): Result<DrawingSettings> = error("unused")

    override suspend fun updateDrawingSettings(update: DrawingSettingsUpdate): Result<DrawingSettings> = error("unused")

    override fun openLibrarySocket(listener: LibraryEventListener): WebSocket? = error("unused")

    override fun openPageSocket(
        pageId: String,
        listener: PageEventListener,
    ): PageSocket? = error("unused")

    override fun shutdown() = error("unused")
}
