//! The user's drawing settings (#260, protocol 10): what follows a user from
//! device to device rather than living on one of them.
//!
//! The server holds the canonical copy; a device's is a cache plus whatever it
//! has changed and not yet been answered for. Two things are in it today — the
//! pen preset and the paper new pages start with — and the shape is the one
//! the "pencil case" grows into without being replaced: `tools` is a
//! collection keyed by tool id, and a further preference is a further member
//! beside `new_page_paper`.
//!
//! **Newest arrival wins, and an older update never comes back.** Updates are
//! applied in the order the server receives them. Each carries the id of the
//! client that made it and that client's own counter, and the server remembers
//! the highest counter it has applied per client: an update at or below it is
//! a duplicate, a retry whose answer was lost, or one overtaken on the way,
//! and is answered with the settings as they stand without being applied.

use serde::{Deserialize, Serialize};

use crate::{Paper, StrokeStyle};

/// The id of the one tool this version configures: the pen.
pub const PEN_TOOL_ID: &str = "pen";

/// Bounds of [`DrawingSettingsUpdate::client_id`]'s length.
pub const MIN_CLIENT_ID_LEN: usize = 8;
pub const MAX_CLIENT_ID_LEN: usize = 64;

/// The largest [`DrawingSettingsUpdate::client_seq`]: what a signed 64-bit
/// column holds.
pub const MAX_CLIENT_SEQ: u64 = i64::MAX as u64;

/// One configured tool: which tool, and the style it draws with.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ToolPreset {
    /// Which tool this configures. Only [`PEN_TOOL_ID`] exists in protocol 10.
    pub id: String,
    pub style: StrokeStyle,
}

impl ToolPreset {
    /// The pen a user who has never changed it draws with.
    pub fn default_pen() -> Self {
        Self {
            id: PEN_TOOL_ID.to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
        }
    }
}

/// A user's drawing settings, as `GET /settings/drawing` answers them and the
/// `drawing-settings-changed` library event carries them. Always whole: every
/// tool this version knows is in `tools`, changed or not.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct DrawingSettings {
    /// Counts the updates applied to this user's settings; `0` for a user who
    /// has never changed any. A device keeps the highest it has seen and
    /// ignores anything older, so a late answer or event never rolls it back.
    pub revision: u64,
    /// The configured tools, one per tool id.
    pub tools: Vec<ToolPreset>,
    /// The paper a page the user creates starts with.
    pub new_page_paper: Paper,
}

impl Default for DrawingSettings {
    /// What a user seen for the first time has: nothing stored, revision `0`.
    fn default() -> Self {
        Self {
            revision: 0,
            tools: vec![ToolPreset::default_pen()],
            new_page_paper: Paper::None,
        }
    }
}

impl DrawingSettings {
    /// The style of the tool `id` names, when it is configured.
    pub fn tool_style(&self, id: &str) -> Option<&StrokeStyle> {
        self.tools
            .iter()
            .find(|tool| tool.id == id)
            .map(|tool| &tool.style)
    }
}

/// `PATCH /settings/drawing`: a change to some of the settings. What it does
/// not name is left as it is, so two devices changing different settings never
/// undo each other.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct DrawingSettingsUpdate {
    /// The installation that made the change: an id it mints once and keeps
    /// (8 to 64 of `A-Z a-z 0-9 _ -`). Only ever compared for equality.
    pub client_id: String,
    /// That installation's own counter, from `1`, higher for every change it
    /// makes. An update at or below the highest already applied for
    /// `client_id` is not applied.
    pub client_seq: u64,
    /// Tools to configure, replacing the preset of each tool id named.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tools: Vec<ToolPreset>,
    /// The paper new pages start with, when it changes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub new_page_paper: Option<Paper>,
}

impl DrawingSettingsUpdate {
    /// Whether the update is one the server applies. Rejected, never repaired:
    /// the same posture as [`StrokeStyle::validate`].
    pub fn validate(&self) -> Result<(), &'static str> {
        if !is_client_id(&self.client_id) {
            return Err("client_id must be 8 to 64 of A-Z a-z 0-9 _ -");
        }
        if !(1..=MAX_CLIENT_SEQ).contains(&self.client_seq) {
            return Err("client_seq must be 1 or more");
        }
        if self.tools.is_empty() && self.new_page_paper.is_none() {
            return Err("the update changes nothing");
        }
        for (index, tool) in self.tools.iter().enumerate() {
            if tool.id != PEN_TOOL_ID {
                return Err("unknown tool id");
            }
            if self.tools[..index].iter().any(|other| other.id == tool.id) {
                return Err("a tool id is named twice");
            }
            tool.style.validate()?;
        }
        Ok(())
    }
}

/// Whether `id` has the shape of a [`DrawingSettingsUpdate::client_id`].
pub fn is_client_id(id: &str) -> bool {
    (MIN_CLIENT_ID_LEN..=MAX_CLIENT_ID_LEN).contains(&id.len())
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

#[cfg(test)]
mod tests {
    use super::*;

    fn update() -> DrawingSettingsUpdate {
        DrawingSettingsUpdate {
            client_id: "client_0123456789".to_string(),
            client_seq: 1,
            tools: vec![ToolPreset::default_pen()],
            new_page_paper: Some(Paper::RuledWide),
        }
    }

    #[test]
    fn a_new_user_has_the_default_pen_and_blank_paper() {
        let settings = DrawingSettings::default();
        assert_eq!(settings.revision, 0);
        assert_eq!(settings.new_page_paper, Paper::None);
        assert_eq!(
            settings.tool_style(PEN_TOOL_ID),
            Some(&StrokeStyle::default_solid_round_pressure())
        );
        assert_eq!(settings.tool_style("highlighter"), None);
    }

    #[test]
    fn a_well_formed_update_is_valid_with_either_setting_alone() {
        assert_eq!(update().validate(), Ok(()));
        assert_eq!(
            DrawingSettingsUpdate {
                tools: Vec::new(),
                ..update()
            }
            .validate(),
            Ok(())
        );
        assert_eq!(
            DrawingSettingsUpdate {
                new_page_paper: None,
                ..update()
            }
            .validate(),
            Ok(())
        );
    }

    #[test]
    fn an_update_that_changes_nothing_is_invalid() {
        let empty = DrawingSettingsUpdate {
            tools: Vec::new(),
            new_page_paper: None,
            ..update()
        };
        assert_eq!(empty.validate(), Err("the update changes nothing"));
    }

    #[test]
    fn the_client_id_is_bounded_and_plain() {
        for id in ["client_1", "0123abcd-0123-abcd", &"a".repeat(64)] {
            assert!(is_client_id(id), "{id}");
        }
        for id in [
            "",
            "short",
            &"a".repeat(65),
            "has space",
            "né-client",
            "a/b/c/d/e",
        ] {
            assert!(!is_client_id(id), "{id}");
            let invalid = DrawingSettingsUpdate {
                client_id: id.to_string(),
                ..update()
            };
            assert!(invalid.validate().is_err(), "{id}");
        }
    }

    #[test]
    fn the_client_seq_starts_at_one_and_fits_a_signed_column() {
        for seq in [0, MAX_CLIENT_SEQ + 1, u64::MAX] {
            let invalid = DrawingSettingsUpdate {
                client_seq: seq,
                ..update()
            };
            assert_eq!(invalid.validate(), Err("client_seq must be 1 or more"));
        }
        let last = DrawingSettingsUpdate {
            client_seq: MAX_CLIENT_SEQ,
            ..update()
        };
        assert_eq!(last.validate(), Ok(()));
    }

    #[test]
    fn only_the_pen_is_a_tool_and_only_once() {
        let mut unknown = update();
        unknown.tools[0].id = "highlighter".to_string();
        assert_eq!(unknown.validate(), Err("unknown tool id"));

        let mut twice = update();
        twice.tools.push(ToolPreset::default_pen());
        assert_eq!(twice.validate(), Err("a tool id is named twice"));
    }

    #[test]
    fn a_tool_style_is_held_to_the_stroke_style_rules() {
        let mut lowercase = update();
        lowercase.tools[0].style.parameters.color = "#ff0000".to_string();
        assert_eq!(lowercase.validate(), Err("color must be uppercase #RRGGBB"));

        let mut wide = update();
        wide.tools[0].style.parameters.width = 64.0;
        assert_eq!(
            wide.validate(),
            Err("width must be 1.0..32.0 in 0.5 increments")
        );
    }

    #[test]
    fn an_absent_setting_is_absent_on_the_wire() {
        let paper_only = DrawingSettingsUpdate {
            tools: Vec::new(),
            ..update()
        };
        assert_eq!(
            serde_json::to_value(&paper_only).expect("serialises"),
            serde_json::json!({
                "client_id": "client_0123456789",
                "client_seq": 1,
                "new_page_paper": "ruled-wide",
            })
        );
        let parsed: DrawingSettingsUpdate = serde_json::from_value(serde_json::json!({
            "client_id": "client_0123456789",
            "client_seq": 2,
        }))
        .expect("both settings are optional");
        assert!(parsed.tools.is_empty());
        assert_eq!(parsed.new_page_paper, None);
    }
}
