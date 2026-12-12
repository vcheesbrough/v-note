use std::fs;
use std::path::Path;

use protocol::{
    CreatePageRequest, DEFAULT_PEN_WIDTH, DrawingSettings, DrawingSettingsUpdate,
    GRID_SPACING_LARGE, GRID_SPACING_SMALL, HealthResponse, LibraryEvent, ListPagesResponse,
    MARGIN_COLOR, MARGIN_LINE_WIDTH, MARGIN_X, MAX_PAPER_MARKS_PER_AXIS,
    MIN_PAPER_MARK_DEVICE_PITCH, MIN_PAPER_MARK_DEVICE_WIDTH, MIN_PRESSURE_WIDTH, MeResponse,
    MetaResponse, PROTOCOL_VERSION, PageClientMessage, PageReplay, PageServerMessage, PageSummary,
    Paper, RULE_COLOR, RULE_LINE_WIDTH, RULE_SPACING_NARROW, RULE_SPACING_WIDE,
    RealtimeTicketResponse, SOLID_ROUND_PRESSURE_STYLE_VERSION, Stroke, StrokeBatch, StrokePoint,
    StrokeStyle, TelemetryConfigResponse, WorldViewport, paper_marks,
};

fn fixture_path(path: &str) -> std::path::PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("..")
        .join("contracts")
        .join("fixtures")
        .join(path)
}

fn fixture(path: &str) -> String {
    fs::read_to_string(fixture_path(path)).expect("fixture should be readable")
}

#[test]
fn deserializes_health_fixture() {
    let parsed: HealthResponse =
        serde_json::from_str(&fixture("health.json")).expect("health fixture should parse");
    assert_eq!(parsed.status, "ok");
}

#[test]
fn deserializes_meta_fixture() {
    let parsed: MetaResponse =
        serde_json::from_str(&fixture("meta.json")).expect("meta fixture should parse");
    assert_eq!(parsed.app_name, "sovereign-notes");
    assert_eq!(parsed.protocol_version, PROTOCOL_VERSION);
}

#[test]
fn deserializes_me_fixture() {
    let parsed: MeResponse =
        serde_json::from_str(&fixture("me.json")).expect("me fixture should parse");
    assert_eq!(parsed.sub, "sovereign-notes-test-service-account");
    assert_eq!(parsed.email.as_deref(), Some("test@example.com"));
}

#[test]
fn deserializes_telemetry_config_fixture() {
    let parsed: TelemetryConfigResponse = serde_json::from_str(&fixture("telemetry-config.json"))
        .expect("telemetry config fixture should parse");
    assert_eq!(parsed.endpoint, "https://sovereign-notes-dev.desync.link");
    assert!(!parsed.access_token.is_empty());
    assert_eq!(parsed.expires_at, 1_790_000_000);
}

#[test]
fn deserializes_stroke_fixtures() {
    let stroke: Stroke =
        serde_json::from_str(&fixture("stroke.json")).expect("stroke fixture should parse");
    assert_eq!(stroke.id, "stroke_fixture_1");
    assert_eq!(stroke.style.parameters.color, "#006400");
    assert_eq!(stroke.style.parameters.width, 4.0);
    assert!(stroke.style.validate().is_ok());
    assert_eq!(stroke.points.len(), 3);
    // MVP omits pressure entirely.
    assert!(stroke.points.iter().all(|point| point.pressure.is_none()));

    let batch: StrokeBatch = serde_json::from_str(&fixture("stroke-batch.json"))
        .expect("stroke batch fixture should parse");
    assert_eq!(batch.seq, 1);
    assert_eq!(batch.strokes.len(), 1);
}

/// Golden page-replay: bbox and point/stroke counts are pinned so every client
/// (Android Compose + SPA Canvas2D) renders identical geometry. A drift in
/// coordinate handling on any client breaks this contract.
#[test]
fn page_replay_golden_geometry() {
    let replay: PageReplay = serde_json::from_str(&fixture("page-replay.json"))
        .expect("page replay fixture should parse");

    // Sequences are strictly monotonic and match the declared head.
    assert_eq!(replay.last_seq, 2);
    let seqs: Vec<u64> = replay.batches.iter().map(|batch| batch.seq).collect();
    assert_eq!(seqs, vec![1, 2]);

    let strokes: Vec<&Stroke> = replay
        .batches
        .iter()
        .flat_map(|batch| batch.strokes.iter())
        .collect();
    assert_eq!(strokes.len(), 3, "stroke count");

    let point_count: usize = strokes.iter().map(|stroke| stroke.points.len()).sum();
    assert_eq!(point_count, 7, "total point count");

    let mut min_x = f64::INFINITY;
    let mut min_y = f64::INFINITY;
    let mut max_x = f64::NEG_INFINITY;
    let mut max_y = f64::NEG_INFINITY;
    for point in strokes.iter().flat_map(|stroke| stroke.points.iter()) {
        min_x = min_x.min(point.x);
        min_y = min_y.min(point.y);
        max_x = max_x.max(point.x);
        max_y = max_y.max(point.y);
    }
    assert_eq!(
        (min_x, min_y, max_x, max_y),
        (5.0, 8.0, 100.0, 90.0),
        "bbox"
    );
}

/// The pressure fixture parses, carries per-point pressure, and validates —
/// while a point without pressure is allowed and renders at full width.
#[test]
fn deserializes_pressure_stroke_fixture() {
    let stroke: Stroke = serde_json::from_str(&fixture("stroke-pressure.json"))
        .expect("pressure stroke fixture should parse");
    assert_eq!(
        stroke.style.style_version,
        SOLID_ROUND_PRESSURE_STYLE_VERSION
    );
    assert!(stroke.validate().is_ok(), "stroke with pressure is valid");
    assert_eq!(stroke.points.len(), 4);
    assert_eq!(stroke.points[0].pressure, Some(0.0));
    assert_eq!(stroke.points[2].pressure, Some(1.0));
    // A point may omit pressure; it renders at full width.
    assert_eq!(stroke.points[3].pressure, None);
    let full = stroke.style.parameters.width;
    assert_eq!(stroke.style.rendered_width(stroke.points[3].pressure), full);
}

/// Round-trip a stroke: `pressure` survives serialization and absent
/// pressure stays absent (never serialized as `null`).
#[test]
fn pressure_survives_round_trip() {
    let stroke = Stroke {
        id: "rt".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![
            StrokePoint {
                x: 0.0,
                y: 0.0,
                t: 0,
                pressure: Some(0.25),
            },
            StrokePoint {
                x: 1.0,
                y: 1.0,
                t: 8,
                pressure: None,
            },
        ],
    };
    let json = serde_json::to_string(&stroke).expect("serialize");
    assert!(
        !json.contains("null"),
        "absent pressure must be omitted, not null"
    );
    let back: Stroke = serde_json::from_str(&json).expect("deserialize");
    assert_eq!(back, stroke);
}

/// The shared pressure→width curve: full preset width at p=1, an absolute
/// MIN_PRESSURE_WIDTH floor at p=0, linear between.
#[test]
fn rendered_width_follows_shared_curve() {
    let style = StrokeStyle::default_solid_round_pressure();
    let w = DEFAULT_PEN_WIDTH; // 4.0
    let floor = MIN_PRESSURE_WIDTH; // 1.5, < 4.0
    assert_eq!(style.rendered_width(Some(1.0)), w);
    assert_eq!(
        style.rendered_width(None),
        w,
        "absent pressure = full width"
    );
    assert!((style.rendered_width(Some(0.0)) - floor).abs() < 1e-9);
    let mid = floor + (w - floor) * 0.5;
    assert!((style.rendered_width(Some(0.5)) - mid).abs() < 1e-9);
    // Out-of-range pressure is clamped for *rendering* (validation rejects it
    // on the wire, but a renderer must stay in bounds defensively).
    assert_eq!(style.rendered_width(Some(5.0)), w);
    assert!((style.rendered_width(Some(-1.0)) - floor).abs() < 1e-9);

    // The floor is absolute, so a wide pen tapers far below its preset width.
    let mut wide = StrokeStyle::default_solid_round_pressure();
    wide.parameters.width = 32.0;
    assert!((wide.rendered_width(Some(0.0)) - floor).abs() < 1e-9);
    assert_eq!(wide.rendered_width(Some(1.0)), 32.0);

    // A pen thinner than the floor never exceeds its own preset (no taper range).
    let mut thin = StrokeStyle::default_solid_round_pressure();
    thin.parameters.width = 1.0;
    assert_eq!(thin.rendered_width(Some(0.0)), 1.0);
    assert_eq!(thin.rendered_width(Some(1.0)), 1.0);
}

/// Pressure is legal on any valid stroke, but only when finite and in `0..=1`.
#[test]
fn stroke_validation_enforces_pressure_rules() {
    let point_with = |pressure: Option<f64>| StrokePoint {
        x: 0.0,
        y: 0.0,
        t: 0,
        pressure,
    };

    // Out-of-range and non-finite pressure is rejected, never clamped.
    for bad in [1.5_f64, -0.1, f64::NAN, f64::INFINITY] {
        let stroke = Stroke {
            id: "c".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![point_with(Some(bad))],
        };
        assert!(
            stroke.validate().is_err(),
            "pressure {bad} must be rejected"
        );
    }

    // The closed interval and absent pressure are both accepted.
    for good in [Some(0.0), Some(1.0), Some(0.42), None] {
        let stroke = Stroke {
            id: "d".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![point_with(good)],
        };
        assert!(
            stroke.validate().is_ok(),
            "pressure {good:?} must be accepted"
        );
    }
}

/// `solid_round` v1 (the retired constant-width style) is permanently invalid.
/// Stored v1 ink was migrated up to v2 in iteration 48, so a `1` can only now
/// arrive from a stale client or a hand-rolled payload — and the number is never
/// reused, so accepting it would silently reinterpret what it used to mean.
#[test]
fn style_version_one_is_rejected_forever() {
    let mut retired = StrokeStyle::default_solid_round_pressure();
    retired.style_version = 1;
    assert_eq!(retired.validate(), Err("unsupported style"));

    // …and it is rejected through the whole-stroke path too, not just the style.
    let stroke = Stroke {
        id: "legacy".to_string(),
        style: retired,
        points: vec![StrokePoint {
            x: 0.0,
            y: 0.0,
            t: 0,
            pressure: None,
        }],
    };
    assert_eq!(stroke.validate(), Err("unsupported style"));

    // A v1 payload as it was actually stored on the wire fails to validate
    // after deserializing — the shape still parses, the style no longer passes.
    let wire = r##"{"id":"legacy","style":{"tool_kind":"solid_round","style_version":1,
        "parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}},
        "points":[{"x":40.0,"y":40.0,"t":0}]}"##;
    let parsed: Stroke = serde_json::from_str(wire).expect("v1 shape still parses");
    assert_eq!(parsed.validate(), Err("unsupported style"));
}

/// The migration that lifted v1 ink to v2 changed only the discriminator, and
/// that is lossless because a pressure-less stroke renders at constant full
/// width — exactly what v1's constant-width nib drew.
#[test]
fn migrated_v1_ink_keeps_its_constant_width() {
    let style = StrokeStyle::default_solid_round_pressure();
    let widths: Vec<f64> = [None, None, None]
        .iter()
        .map(|&pressure| style.rendered_width(pressure))
        .collect();
    assert_eq!(widths, vec![DEFAULT_PEN_WIDTH; 3]);
}

#[test]
fn deserializes_page_channel_fixtures() {
    let subscribe: PageClientMessage = serde_json::from_str(&fixture("page-client-subscribe.json"))
        .expect("subscribe fixture should parse");
    assert!(matches!(
        subscribe,
        PageClientMessage::Subscribe { from_seq: 0 }
    ));

    let commit: PageClientMessage = serde_json::from_str(&fixture("page-client-commit-batch.json"))
        .expect("commit-batch fixture should parse");
    assert!(matches!(commit, PageClientMessage::CommitBatch { .. }));

    let welcome: PageServerMessage = serde_json::from_str(&fixture("page-server-welcome.json"))
        .expect("welcome fixture should parse");
    assert!(matches!(welcome, PageServerMessage::Welcome { .. }));

    let server_batch: PageServerMessage =
        serde_json::from_str(&fixture("page-server-stroke-batch.json"))
            .expect("server stroke-batch fixture should parse");
    match server_batch {
        PageServerMessage::StrokeBatch(batch) => assert_eq!(batch.seq, 1),
        other => panic!("expected stroke-batch, got {other:?}"),
    }

    let replay: PageServerMessage = serde_json::from_str(&fixture("page-server-page-replay.json"))
        .expect("server page-replay fixture should parse");
    match replay {
        PageServerMessage::PageReplay(replay) => {
            assert_eq!(replay.last_seq, 2);
            assert_eq!(
                replay
                    .batches
                    .iter()
                    .map(|batch| batch.seq)
                    .collect::<Vec<_>>(),
                vec![1, 2],
                "replay batches arrive in seq order"
            );
            assert_eq!(
                replay.tombstones.len(),
                1,
                "tombstones ride in the same frame"
            );
        }
        other => panic!("expected page-replay, got {other:?}"),
    }
}

/// A replay frame has delete-wins already applied by the server, so no stroke
/// it carries may be named by a tombstone in the same frame. Both golden
/// payloads are held to that, because a client that had to re-filter would be
/// a client that can render an erased stroke.
#[test]
fn page_replay_fixtures_carry_no_tombstoned_strokes() {
    for (name, replay) in [
        (
            "page-replay.json",
            serde_json::from_str::<PageReplay>(&fixture("page-replay.json"))
                .expect("page replay fixture should parse"),
        ),
        (
            "page-server-page-replay.json",
            match serde_json::from_str::<PageServerMessage>(&fixture(
                "page-server-page-replay.json",
            ))
            .expect("server page-replay fixture should parse")
            {
                PageServerMessage::PageReplay(replay) => replay,
                other => panic!("expected page-replay, got {other:?}"),
            },
        ),
    ] {
        assert!(
            !replay.tombstones.is_empty(),
            "{name} should exercise the tombstone path"
        );
        let deleted: std::collections::HashSet<&str> = replay
            .tombstones
            .iter()
            .flat_map(|batch| batch.stroke_ids.iter().map(String::as_str))
            .collect();
        for stroke in replay.batches.iter().flat_map(|batch| batch.strokes.iter()) {
            assert!(
                !deleted.contains(stroke.id.as_str()),
                "{name}: stroke {} is tombstoned but still in the replay",
                stroke.id
            );
        }
    }
}

#[test]
fn page_error_correlates_tombstone_failures_and_accepts_legacy_errors() {
    let correlated = PageServerMessage::Error {
        code: "tombstone_failed".to_string(),
        message: "could not persist deleted strokes".to_string(),
        client_mutation_id: Some("erase_fixture_1".to_string()),
    };
    let json = serde_json::to_value(correlated).expect("page error should serialize");
    assert_eq!(json["client_mutation_id"], "erase_fixture_1");

    let legacy: PageServerMessage = serde_json::from_str(
        r#"{"type":"error","code":"commit_failed","message":"Commit failed"}"#,
    )
    .expect("page errors without a mutation id should remain compatible");
    assert!(matches!(
        legacy,
        PageServerMessage::Error {
            client_mutation_id: None,
            ..
        }
    ));
}

#[test]
fn deserializes_page_fixtures() {
    let page: PageSummary =
        serde_json::from_str(&fixture("page.json")).expect("page fixture should parse");
    assert_eq!(page.title, "Meeting notes");
    assert_eq!(page.paper, Paper::RuledMarginNarrow);

    let list: ListPagesResponse =
        serde_json::from_str(&fixture("pages.json")).expect("pages fixture should parse");
    assert_eq!(list.pages.len(), 1);
    assert_eq!(list.pages[0].paper, Paper::SquaredLarge);

    let create: CreatePageRequest = serde_json::from_str(&fixture("create-page.json"))
        .expect("create page fixture should parse");
    assert_eq!(create.title.as_deref(), Some("Meeting notes"));
    assert_eq!(create.paper, Paper::RuledWide);
}

/// #159: Android mints its own page id offline and sends it on create. The id
/// is optional and omitted when absent, so the SPA's server-picked create is
/// byte-for-byte what it was.
#[test]
fn create_page_carries_an_optional_client_minted_id() {
    let create: CreatePageRequest = serde_json::from_str(&fixture("create-page-with-id.json"))
        .expect("create page with id fixture should parse");
    assert_eq!(
        create.id.as_deref(),
        Some("page_0123456789abcdef0123456789abcdef")
    );
    assert_eq!(create.title.as_deref(), Some(""));
    assert_eq!(create.paper, Paper::None);
    assert!(protocol::is_page_id(
        create.id.as_deref().unwrap_or_default()
    ));

    // The exact body Android sends, title omitted.
    let minimal: CreatePageRequest =
        serde_json::from_str(r#"{"id":"page_0123456789abcdef0123456789abcdef","paper":"none"}"#)
            .expect("a create without a title should parse");
    assert_eq!(minimal.title, None);

    let server_picked: CreatePageRequest =
        serde_json::from_str(&fixture("create-page.json")).expect("create page fixture");
    assert_eq!(server_picked.id, None);
    let emitted = serde_json::to_value(&server_picked).expect("serialisable");
    assert!(
        emitted.get("id").is_none(),
        "an absent id is omitted, not null: {emitted}"
    );
}

#[test]
fn a_page_id_is_page_and_32_lowercase_hex_digits() {
    for valid in [
        "page_0123456789abcdef0123456789abcdef",
        "page_00000000000000000000000000000000",
    ] {
        assert!(protocol::is_page_id(valid), "{valid}");
    }
    for invalid in [
        "",
        "page_",
        "0123456789abcdef0123456789abcdef",
        "page_0123456789ABCDEF0123456789abcdef",
        "page_0123456789abcdef0123456789abcde",
        "page_0123456789abcdef0123456789abcdef0",
        "page_0123456789abcdef0123456789abcdeg",
        "Page_0123456789abcdef0123456789abcdef",
        "page-0123456789abcdef0123456789abcdef",
        "page_0123456789abcdef0123456789abcdé",
        " page_0123456789abcdef0123456789abcdef",
        "page_01j00000000000000000000000",
    ] {
        assert!(!protocol::is_page_id(invalid), "{invalid:?}");
    }
}

/// Pre-v5 payloads carry no `paper` and must keep parsing as blank pages, so an
/// older client's JSON is never rejected or mis-rendered.
#[test]
fn legacy_payloads_without_paper_default_to_none() {
    let page: PageSummary = serde_json::from_str(
        r#"{"id":"page_1","title":"t","created_at":"2026-01-01T00:00:00Z",
            "updated_at":"2026-01-01T00:00:00Z","thumbnail":{"status":"empty"}}"#,
    )
    .expect("pre-v5 page should parse");
    assert_eq!(page.paper, Paper::None);

    let create: CreatePageRequest =
        serde_json::from_str(r#"{"title":"t"}"#).expect("pre-v5 create should parse");
    assert_eq!(create.paper, Paper::None);

    let welcome: PageServerMessage =
        serde_json::from_str(r#"{"type":"welcome","session_id":"session_1","last_seq":0}"#)
            .expect("pre-v5 welcome should parse");
    match welcome {
        PageServerMessage::Welcome { paper, .. } => assert_eq!(paper, Paper::None),
        other => panic!("expected welcome, got {other:?}"),
    }

    // Unknown paper values are rejected outright rather than silently blanked —
    // a typo must never be persisted as "no paper".
    assert!(serde_json::from_str::<Paper>(r#""ruled-margin-huge""#).is_err());
}

#[test]
fn deserializes_paper_channel_fixtures() {
    let set: PageClientMessage = serde_json::from_str(&fixture("page-client-set-paper.json"))
        .expect("set-paper fixture should parse");
    match set {
        PageClientMessage::SetPaper {
            ref client_mutation_id,
            paper,
        } => {
            assert_eq!(client_mutation_id, "paper_fixture_1");
            assert_eq!(paper, Paper::RuledMarginNarrow);
        }
        other => panic!("expected set-paper, got {other:?}"),
    }
    let reserialized = serde_json::to_value(&set).expect("set-paper should serialize");
    assert_eq!(reserialized["type"], "set-paper");
    assert_eq!(reserialized["paper"], "ruled-margin-narrow");

    let changed: PageServerMessage =
        serde_json::from_str(&fixture("page-server-paper-changed.json"))
            .expect("paper-changed fixture should parse");
    match changed {
        PageServerMessage::PaperChanged { paper, revision } => {
            assert_eq!(paper, Paper::RuledMarginNarrow);
            assert_eq!(revision, 3);
        }
        other => panic!("expected paper-changed, got {other:?}"),
    }

    let welcome: PageServerMessage = serde_json::from_str(&fixture("page-server-welcome.json"))
        .expect("welcome fixture should parse");
    match welcome {
        PageServerMessage::Welcome { paper, .. } => assert_eq!(paper, Paper::SquaredSmall),
        other => panic!("expected welcome, got {other:?}"),
    }
}

// ---- Shared paper geometry golden ----------------------------------------
//
// `contracts/fixtures/paper-geometry.json` is the cross-language lock between
// `protocol::paper` and its Kotlin mirror (`ink/Paper.kt`): both sides assert
// the *same* file, so parity is proved rather than eyeballed. Regenerate with
// `cargo test -p protocol --test contracts regenerate_paper_geometry_golden -- --ignored`
// after an intentional geometry change, and update the Kotlin mirror in the
// same commit.

const PAPER_GEOMETRY_FIXTURE: &str = "paper-geometry.json";

/// Viewports chosen to pin the behaviours that are easy to get wrong in a
/// second implementation: negative coordinates, the per-family cull, the
/// never-culled margin, margin clipped out of view, and a thumbnail-scale view.
fn paper_geometry_cases() -> Vec<(&'static str, Paper, WorldViewport)> {
    let mut cases: Vec<(&'static str, Paper, WorldViewport)> = Paper::ALL
        .into_iter()
        .map(|paper| {
            (
                "origin-window",
                paper,
                WorldViewport::new(-200.0, -200.0, 400.0, 350.0, 1.0),
            )
        })
        .collect();
    cases.extend([
        (
            "offset-window",
            Paper::SquaredSmall,
            WorldViewport::new(37.0, -211.0, 154.0, -19.0, 2.0),
        ),
        // The cull is graded by pitch, so at one scale the fine paper vanishes
        // while the coarse one still draws. (A squared paper's two families
        // share a pitch, so they always cull together — the grading shows up
        // between papers, not between one paper's axes.)
        (
            "fine-paper-culled",
            Paper::SquaredSmall,
            WorldViewport::new(-500.0, -500.0, 500.0, 500.0, 0.035),
        ),
        (
            "coarse-paper-kept",
            Paper::SquaredLarge,
            WorldViewport::new(-500.0, -500.0, 500.0, 500.0, 0.035),
        ),
        (
            "rules-culled-margin-kept",
            Paper::RuledMarginNarrow,
            WorldViewport::new(-5000.0, -5000.0, 5000.0, 5000.0, 0.001),
        ),
        (
            "margin-out-of-view",
            Paper::RuledMarginWide,
            WorldViewport::new(500.0, -100.0, 900.0, 100.0, 1.0),
        ),
        (
            "margin-aligned-with-grid",
            Paper::SquaredSmall,
            WorldViewport::new(0.0, 0.0, 600.0, 200.0, 1.0),
        ),
        (
            "thumbnail-scale",
            Paper::RuledMarginWide,
            WorldViewport::new(-12.0, -8.0, 228.0, 152.0, 1.0),
        ),
    ]);
    cases
}

fn paper_geometry_golden() -> serde_json::Value {
    let constants = serde_json::json!({
        "rule_spacing_narrow": RULE_SPACING_NARROW,
        "rule_spacing_wide": RULE_SPACING_WIDE,
        "grid_spacing_small": GRID_SPACING_SMALL,
        "grid_spacing_large": GRID_SPACING_LARGE,
        "margin_x": MARGIN_X,
        "rule_line_width": RULE_LINE_WIDTH,
        "margin_line_width": MARGIN_LINE_WIDTH,
        "rule_color": RULE_COLOR,
        "margin_color": MARGIN_COLOR,
        "min_paper_mark_device_pitch": MIN_PAPER_MARK_DEVICE_PITCH,
        "min_paper_mark_device_width": MIN_PAPER_MARK_DEVICE_WIDTH,
        "max_paper_marks_per_axis": MAX_PAPER_MARKS_PER_AXIS,
    });
    let papers: Vec<serde_json::Value> = Paper::ALL
        .into_iter()
        .map(|paper| {
            serde_json::json!({
                "wire_value": paper.wire_value(),
                "label": paper.label(),
                "rule_spacing": paper.rule_spacing(),
                "column_spacing": paper.column_spacing(),
                "has_margin": paper.has_margin(),
            })
        })
        .collect();
    let cases: Vec<serde_json::Value> = paper_geometry_cases()
        .into_iter()
        .map(|(name, paper, viewport)| {
            let marks: Vec<serde_json::Value> = paper_marks(paper, &viewport)
                .into_iter()
                .map(|mark| {
                    serde_json::json!({
                        "kind": mark.kind,
                        "position": mark.position,
                        "world_width": mark.world_width(),
                        "color": mark.kind.color(),
                    })
                })
                .collect();
            serde_json::json!({
                "name": name,
                "paper": paper.wire_value(),
                "viewport": {
                    "min_x": viewport.min_x,
                    "min_y": viewport.min_y,
                    "max_x": viewport.max_x,
                    "max_y": viewport.max_y,
                    "scale": viewport.scale,
                },
                "marks": marks,
            })
        })
        .collect();
    // The grain is part of the shared spec, so the golden pins it as well.
    // Sampling plus a checksum keeps the fixture small while still failing on a
    // single divergent cell.
    let tile = protocol::paper_texture_tile();
    let checksum = tile.iter().enumerate().fold(0u64, |acc, (index, alpha)| {
        acc.wrapping_mul(31)
            .wrapping_add((index as u64) ^ u64::from(*alpha))
    });
    let samples: Vec<serde_json::Value> = [
        (0u32, 0u32),
        (1, 0),
        (7, 3),
        (13, 29),
        (31, 31),
        (32, 48),
        (63, 63),
    ]
    .into_iter()
    .map(|(x, y)| {
        serde_json::json!({ "x": x, "y": y, "alpha": protocol::paper_texture_alpha(x, y) })
    })
    .collect();
    let texture = serde_json::json!({
        "tile_size": protocol::PAPER_TEXTURE_TILE_SIZE,
        "color": protocol::PAPER_TEXTURE_COLOR,
        "max_alpha": protocol::PAPER_TEXTURE_MAX_ALPHA,
        "covered_cells": tile.iter().filter(|alpha| **alpha > 0).count(),
        // A string, not a number: the fold is a u64 and exceeds both
        // `Long.MAX_VALUE` and JavaScript's exact-integer range, so any JSON
        // consumer that parsed it as a number could silently round it.
        "checksum": checksum.to_string(),
        "samples": samples,
    });

    serde_json::json!({
        "constants": constants,
        "papers": papers,
        "cases": cases,
        "texture": texture,
    })
}

#[test]
fn paper_geometry_matches_golden() {
    let golden: serde_json::Value = serde_json::from_str(&fixture(PAPER_GEOMETRY_FIXTURE))
        .expect("paper geometry golden should parse");
    assert_eq!(
        paper_geometry_golden(),
        golden,
        "paper geometry drifted from the shared golden; if intentional, regenerate \
         it and update the Kotlin mirror in the same commit"
    );
    // The golden is only a lock if it actually pins marks.
    let total: usize = golden["cases"]
        .as_array()
        .expect("cases array")
        .iter()
        .map(|case| case["marks"].as_array().expect("marks array").len())
        .sum();
    assert!(total > 40, "golden should pin a meaningful number of marks");
}

#[test]
#[ignore = "regenerates the shared paper geometry golden"]
fn regenerate_paper_geometry_golden() {
    let json = serde_json::to_string_pretty(&paper_geometry_golden())
        .expect("paper geometry golden should serialize");
    fs::write(fixture_path(PAPER_GEOMETRY_FIXTURE), format!("{json}\n"))
        .expect("paper geometry golden should be writable");
}

#[test]
fn deserializes_realtime_fixtures() {
    let ticket: RealtimeTicketResponse = serde_json::from_str(&fixture("realtime-ticket.json"))
        .expect("realtime ticket fixture should parse");
    assert!(ticket.ticket.starts_with("ticket_"));

    let created: LibraryEvent = serde_json::from_str(&fixture("library-event-page-created.json"))
        .expect("page-created event fixture should parse");
    assert!(matches!(created, LibraryEvent::PageCreated { .. }));

    let deleted: LibraryEvent = serde_json::from_str(&fixture("library-event-page-deleted.json"))
        .expect("page-deleted event fixture should parse");
    assert!(matches!(deleted, LibraryEvent::PageDeleted { .. }));

    let thumbnail: LibraryEvent =
        serde_json::from_str(&fixture("library-event-page-thumbnail-updated.json"))
            .expect("thumbnail event fixture should parse");
    assert!(matches!(
        thumbnail,
        LibraryEvent::PageThumbnailUpdated { .. }
    ));

    let updated: LibraryEvent = serde_json::from_str(&fixture("library-event-page-updated.json"))
        .expect("page-updated event fixture should parse");
    match &updated {
        LibraryEvent::PageUpdated {
            page_id,
            updated_at,
        } => {
            assert!(!page_id.is_empty());
            assert!(!updated_at.is_empty());
        }
        other => panic!("expected page-updated event, got {other:?}"),
    }
    let reserialized = serde_json::to_value(&updated).expect("page-updated should serialize");
    assert_eq!(reserialized["type"], "page-updated");
}

/// Protocol v10 (#260): the drawing settings' fixtures — the settings, an
/// update that changes both, and the library event that carries them — parse
/// to the values clients read, and the update is one the server applies.
#[test]
fn deserializes_drawing_settings_fixtures() {
    let settings: DrawingSettings = serde_json::from_str(&fixture("drawing-settings.json"))
        .expect("drawing settings fixture should parse");
    assert_eq!(settings.revision, 7);
    assert_eq!(settings.new_page_paper, Paper::RuledWide);
    let pen = settings
        .tool_style(protocol::PEN_TOOL_ID)
        .expect("the pen is configured");
    assert_eq!(pen.parameters.color, "#1E3A8A");
    assert_eq!(pen.parameters.width, 6.5);
    assert_eq!(pen.validate(), Ok(()));

    let update: DrawingSettingsUpdate =
        serde_json::from_str(&fixture("drawing-settings-update.json"))
            .expect("drawing settings update fixture should parse");
    assert_eq!(update.validate(), Ok(()));
    assert_eq!(update.client_seq, 12);
    assert_eq!(update.tools, settings.tools);
    assert_eq!(update.new_page_paper, Some(Paper::RuledWide));

    match serde_json::from_str(&fixture("library-event-drawing-settings-changed.json"))
        .expect("drawing-settings-changed fixture should parse")
    {
        LibraryEvent::DrawingSettingsChanged { settings: carried } => {
            assert_eq!(carried, settings);
        }
        other => panic!("expected drawing-settings-changed, got {other:?}"),
    }
}

/// Protocol v9 (#631): the bin's fixtures — the listing, the two new library
/// events, the two new page-channel messages, and the permanently-deleted
/// error class — parse to the variants and values clients branch on.
#[test]
fn deserializes_bin_fixtures() {
    let bin: ListPagesResponse =
        serde_json::from_str(&fixture("bin.json")).expect("bin fixture should parse");
    assert_eq!(
        bin.pages[0].binned_at.as_deref(),
        Some("2026-11-27T21:00:00Z")
    );

    let pages: ListPagesResponse =
        serde_json::from_str(&fixture("pages.json")).expect("pages fixture should parse");
    assert!(
        pages.pages.iter().all(|page| page.binned_at.is_none()),
        "a live page carries no binned_at"
    );

    match serde_json::from_str(&fixture("library-event-page-binned.json"))
        .expect("page-binned event should parse")
    {
        LibraryEvent::PageBinned { page } => assert!(page.binned_at.is_some()),
        other => panic!("expected page-binned, got {other:?}"),
    }
    match serde_json::from_str(&fixture("library-event-page-restored.json"))
        .expect("page-restored event should parse")
    {
        LibraryEvent::PageRestored { page } => assert!(page.binned_at.is_none()),
        other => panic!("expected page-restored, got {other:?}"),
    }

    let binned: PageServerMessage = serde_json::from_str(&fixture("page-server-page-binned.json"))
        .expect("page-binned message should parse");
    assert_eq!(
        binned,
        PageServerMessage::PageBinned {
            binned_at: "2026-11-27T21:00:00Z".to_string()
        }
    );
    let restored: PageServerMessage =
        serde_json::from_str(&fixture("page-server-page-restored.json"))
            .expect("page-restored message should parse");
    assert_eq!(restored, PageServerMessage::PageRestored);

    match serde_json::from_str(&fixture("page-server-error-page-deleted.json"))
        .expect("page_deleted error should parse")
    {
        PageServerMessage::Error {
            code,
            client_mutation_id,
            ..
        } => {
            assert_eq!(code, protocol::PAGE_DELETED_ERROR);
            assert!(client_mutation_id.is_some());
        }
        other => panic!("expected an error, got {other:?}"),
    }
}

/// The handshake fixtures (#404) are what every client's negotiation is
/// tested against: a server one version ahead of this build, still serving
/// the version this build speaks, with a retirement date on it.
#[test]
fn the_handshake_fixtures_describe_a_server_newer_than_this_build() {
    use protocol::versioning::{
        VERSION_NOT_SERVED_STATUS, VersionNotServed, VersionsRequest, VersionsResponse, select,
    };

    let request: VersionsRequest = serde_json::from_str(&fixture("versions-request.json"))
        .expect("versions request fixture should parse");
    let this_build = format!("v{PROTOCOL_VERSION}");
    assert_eq!(request.versions, std::slice::from_ref(&this_build));

    let response: VersionsResponse =
        serde_json::from_str(&fixture("versions.json")).expect("versions fixture should parse");
    let selected = select(&response.versions, |version| {
        request.versions.iter().any(|spoken| spoken == version)
    })
    .expect("the fixture server still serves this build's version");
    assert_eq!(selected.version, this_build);
    assert_eq!(
        selected.deprecated_at.as_deref(),
        Some("2027-06-01T00:00:00Z")
    );

    let refused = fixture("version-not-served.json");
    assert!(VersionNotServed::matches(
        VERSION_NOT_SERVED_STATUS,
        refused.as_bytes()
    ));
}
