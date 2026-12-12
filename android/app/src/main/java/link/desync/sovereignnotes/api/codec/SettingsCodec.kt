package link.desync.sovereignnotes.api.codec

import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.ToolPreset
import org.json.JSONArray
import org.json.JSONObject

// JSON codecs for the user's drawing settings (#260): the REST resource, the
// update sent to change it, and — since the device keeps both — the form they
// are stored in. Held against `contracts/fixtures/` by ContractFixtureTest.

internal fun decodeDrawingSettings(json: JSONObject): DrawingSettings =
    DrawingSettings(
        revision = json.getLong("revision"),
        tools = decodeToolPresets(json.getJSONArray("tools")),
        newPagePaper = Paper.fromWire(json.getString("new_page_paper")) ?: error("Unknown paper"),
    )

internal fun encodeDrawingSettings(settings: DrawingSettings): JSONObject =
    JSONObject()
        .put("revision", settings.revision)
        .put("tools", encodeToolPresets(settings.tools))
        .put("new_page_paper", settings.newPagePaper.wireValue)

// What the update does not change is omitted, never sent as `null`.
internal fun encodeDrawingSettingsUpdate(update: DrawingSettingsUpdate): JSONObject =
    JSONObject().apply {
        put("client_id", update.clientId)
        put("client_seq", update.clientSeq)
        if (update.tools.isNotEmpty()) put("tools", encodeToolPresets(update.tools))
        update.newPagePaper?.let { put("new_page_paper", it.wireValue) }
    }

// Only the device reads an update back: its own, kept until it is answered.
internal fun decodeDrawingSettingsUpdate(json: JSONObject): DrawingSettingsUpdate =
    DrawingSettingsUpdate(
        clientId = json.getString("client_id"),
        clientSeq = json.getLong("client_seq"),
        tools = json.optJSONArray("tools")?.let(::decodeToolPresets).orEmpty(),
        newPagePaper = Paper.fromWire(json.optString("new_page_paper").ifBlank { null }),
    )

private fun decodeToolPresets(array: JSONArray): List<ToolPreset> =
    List(array.length()) { index ->
        val tool = array.getJSONObject(index)
        ToolPreset(id = tool.getString("id"), style = decodeStrokeStyle(tool.getJSONObject("style")))
    }

private fun encodeToolPresets(tools: List<ToolPreset>): JSONArray =
    JSONArray(tools.map { JSONObject().put("id", it.id).put("style", encodeStrokeStyle(it.style)) })
