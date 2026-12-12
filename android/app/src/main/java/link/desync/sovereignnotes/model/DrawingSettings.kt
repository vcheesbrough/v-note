package link.desync.sovereignnotes.model

import link.desync.sovereignnotes.ink.Paper

// The user's drawing settings (#260): what follows the user from device to
// device. The server holds them; the device's copy is a cache plus whatever
// was changed here and not yet answered for. Mirrors `protocol::settings`.

// The one tool protocol 10 configures.
const val PEN_TOOL_ID = "pen"

// One configured tool: which tool, and the style it draws with.
data class ToolPreset(
    val id: String,
    val style: StrokeStyle,
)

data class DrawingSettings(
    // Counts the updates the server applied; 0 for a user who changed none.
    // A snapshot at or below the one held is older and is ignored.
    val revision: Long = 0,
    val tools: List<ToolPreset> = listOf(ToolPreset(PEN_TOOL_ID, StrokeStyle())),
    // The paper a page the user creates starts with.
    val newPagePaper: Paper = Paper.None,
) {
    // The pen's style; the default pen when the server names none.
    val pen: StrokeStyle get() = tools.firstOrNull { it.id == PEN_TOOL_ID }?.style ?: StrokeStyle()

    // These settings with [update] laid over them: each tool it names
    // replaces the preset of that id, and what it does not name stays.
    fun with(update: DrawingSettingsUpdate): DrawingSettings {
        val replaced = update.tools.associateBy { it.id }
        val kept = tools.map { replaced[it.id] ?: it }
        val added = update.tools.filter { tool -> tools.none { it.id == tool.id } }
        return copy(tools = kept + added, newPagePaper = update.newPagePaper ?: newPagePaper)
    }
}

// `PATCH /settings/drawing`: a change to some of the settings. [clientId] is
// this install's id and [clientSeq] its own counter, higher for every change:
// the server applies an update only when its counter is above the last it
// applied for the install, so a retry or a late duplicate changes nothing.
data class DrawingSettingsUpdate(
    val clientId: String,
    val clientSeq: Long,
    val tools: List<ToolPreset> = emptyList(),
    val newPagePaper: Paper? = null,
)
