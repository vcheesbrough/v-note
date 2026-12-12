use protocol::{StrokePoint, StrokeStyle};
use sqlx::postgres::PgPoolOptions;

use super::*;

#[test]
fn renders_png_with_canonical_ink_colour() {
    let bytes = render(
        Paper::None,
        &[Stroke {
            id: "stroke_1".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![
                StrokePoint {
                    x: 0.0,
                    y: 0.0,
                    t: 0,
                    pressure: None,
                },
                StrokePoint {
                    x: 100.0,
                    y: 50.0,
                    t: 10,
                    pressure: None,
                },
            ],
        }],
    )
    .expect("thumbnail should render");
    assert_eq!(&bytes[..8], b"\x89PNG\r\n\x1a\n");
    assert!(bytes.len() > 100);
}

#[test]
fn renders_single_point_strokes_as_dots() {
    let bytes = render(
        Paper::None,
        &[Stroke {
            id: "stroke_1".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![StrokePoint {
                x: 50.0,
                y: 50.0,
                t: 0,
                pressure: None,
            }],
        }],
    )
    .expect("thumbnail should render");
    let pixmap = Pixmap::decode_png(&bytes).expect("thumbnail should decode");
    let (min_x, max_x, min_y, max_y) = ink_bounds(&pixmap);
    assert!((3..=6).contains(&(max_x - min_x + 1)));
    assert!((3..=6).contains(&(max_y - min_y + 1)));
    assert!((min_x + max_x).abs_diff(WIDTH - 1) <= 1);
    assert!((min_y + max_y).abs_diff(HEIGHT - 1) <= 1);
}

/// Green vertical extent (thickness in px) of the rasterized ink at column `x`.
fn column_thickness(pixmap: &Pixmap, x: u32) -> u32 {
    let mut lo = HEIGHT;
    let mut hi = 0;
    let mut found = false;
    for y in 0..HEIGHT {
        let pixel = pixmap.pixel(x, y).expect("pixel should exist");
        if pixel.green() > pixel.red() && pixel.green() > pixel.blue() {
            lo = lo.min(y);
            hi = hi.max(y);
            found = true;
        }
    }
    if found { hi - lo + 1 } else { 0 }
}

/// A v2 stroke whose pressure ramps 0 → 1 must be visibly thinner at the
/// low-pressure end than the high-pressure end.
#[test]
fn pressure_stroke_widens_with_pressure() {
    // Many coalesced samples (as real ink produces) so each short segment
    // takes a progressively larger per-segment width across the ramp.
    let samples = 41;
    let points: Vec<StrokePoint> = (0..samples)
        .map(|i| {
            let f = i as f64 / (samples - 1) as f64;
            StrokePoint {
                x: f * 200.0,
                y: 50.0,
                t: i as i64,
                pressure: Some(f),
            }
        })
        .collect();
    let bytes = render(
        Paper::None,
        &[Stroke {
            id: "pressure_ramp".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points,
        }],
    )
    .expect("thumbnail should render");
    let pixmap = Pixmap::decode_png(&bytes).expect("thumbnail should decode");
    let (min_x, max_x, _, _) = ink_bounds(&pixmap);
    // Sample a few px inside each end to avoid the round-cap taper.
    let low = column_thickness(&pixmap, min_x + 5);
    let high = column_thickness(&pixmap, max_x - 5);
    assert!(
        high > low + 2,
        "high-pressure end must be thicker: low={low}px high={high}px"
    );
}

/// A v2 tap (coincident down/up points) must still render as a dot, not
/// collapse the per-segment ribbon to nothing.
#[test]
fn pressure_tap_renders_as_dot() {
    let bytes = render(
        Paper::None,
        &[Stroke {
            id: "v2_tap".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![
                StrokePoint {
                    x: 50.0,
                    y: 50.0,
                    t: 0,
                    pressure: Some(1.0),
                },
                StrokePoint {
                    x: 50.0,
                    y: 50.0,
                    t: 8,
                    pressure: Some(1.0),
                },
            ],
        }],
    )
    .expect("thumbnail should render");
    let pixmap = Pixmap::decode_png(&bytes).expect("thumbnail should decode");
    let (min_x, max_x, min_y, max_y) = ink_bounds(&pixmap);
    // A visible, roughly round blob (not an empty thumbnail).
    assert!((max_x - min_x + 1) >= 3, "tap dot has visible width");
    assert!((max_y - min_y + 1) >= 3, "tap dot has visible height");
}

/// Ink bounds of everything drawn on a raw pixmap (any non-white pixel).
fn drawn_bounds(pixmap: &Pixmap) -> (u32, u32, u32, u32) {
    let mut min_x = WIDTH;
    let mut max_x = 0;
    let mut min_y = HEIGHT;
    let mut max_y = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            if pixel.red() < 255 || pixel.green() < 255 || pixel.blue() < 255 {
                min_x = min_x.min(x);
                max_x = max_x.max(x);
                min_y = min_y.min(y);
                max_y = max_y.max(y);
            }
        }
    }
    assert!(min_x <= max_x, "expected some ink to be drawn");
    (min_x, max_x, min_y, max_y)
}

/// A short **diagonal** v2 stroke (Δx and Δy each individually under the
/// nib width) must collapse to a dot, matching Android's live-canvas
/// `maxOf(Δx, Δy) < maxWidth` classifier exactly (`InkRenderer.kt`) — even
/// though the true diagonal distance is technically larger. Using the
/// bounding-box diagonal instead would make the library preview disagree
/// with what the page itself renders for the same stroke.
#[test]
fn pressure_stroke_short_diagonal_matches_android_and_collapses_to_dot() {
    let mut pixmap = Pixmap::new(WIDTH, HEIGHT).expect("thumbnail pixmap should allocate");
    pixmap.fill(Color::WHITE);
    let mut paint = Paint::default();
    paint.set_color_rgba8(0, 0, 0, 0xff);
    // Δx = Δy = 3 world units at scale 1: each axis alone is under the 4px
    // full-pressure nib, though the √2 diagonal (≈4.24) is over it.
    let stroke = Stroke {
        id: "diag".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![
            StrokePoint {
                x: 20.0,
                y: 20.0,
                t: 0,
                pressure: Some(1.0),
            },
            StrokePoint {
                x: 23.0,
                y: 23.0,
                t: 8,
                pressure: Some(1.0),
            },
        ],
    };
    render_stroke(
        &mut pixmap,
        &stroke,
        &paint,
        Transform::from_scale(1.0, 1.0),
        1.0,
    );

    let (min_x, max_x, min_y, max_y) = drawn_bounds(&pixmap);
    let width = max_x - min_x + 1;
    let height = max_y - min_y + 1;
    // A dot is roughly as wide as tall (the 4px nib); a line would be
    // visibly elongated along the diagonal.
    assert!(
        width <= 6 && height <= 6,
        "short diagonal stroke should collapse to a dot, matching Android (width={width} height={height})"
    );
}

/// On a dense page (large world extent, so the preview scale is small and
/// the width floor dominates), letter-sized strokes must still render as
/// short lines. The old classification compared the stroke extent against
/// the *boosted* nib, which collapsed every such stroke into a ~20px
/// circle — a full page of handwriting became rows of circles.
#[test]
fn dense_page_short_strokes_stay_lines_not_circles() {
    // A long stroke across the top fixes the page bounds (scale ≈ 0.14);
    // a letter-sized horizontal stroke sits alone in the bottom half.
    let long = Stroke {
        id: "long".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: (0..=10)
            .map(|i| StrokePoint {
                x: i as f64 * 150.0,
                y: 0.0,
                t: i as i64,
                pressure: Some(0.7),
            })
            .collect(),
    };
    let short = Stroke {
        id: "short".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![
            StrokePoint {
                x: 700.0,
                y: 800.0,
                t: 0,
                pressure: Some(0.7),
            },
            StrokePoint {
                x: 730.0,
                y: 800.0,
                t: 8,
                pressure: Some(0.7),
            },
        ],
    };
    let bytes = render(Paper::None, &[long, short]).expect("thumbnail should render");
    let pixmap = Pixmap::decode_png(&bytes).expect("thumbnail should decode");

    // Bounds of the short stroke only: scan the bottom half of the preview.
    // Track the darkest green channel seen too — a stroke rendered at
    // near-zero coverage (e.g. the width-double-scaling bug that made
    // lines ~2px and near-transparent) would still satisfy a bounds-only
    // check while being invisible to a user.
    let mut min_x = WIDTH;
    let mut max_x = 0;
    let mut min_y = HEIGHT;
    let mut max_y = 0;
    let mut darkest_green = 255u8;
    for y in HEIGHT / 2..HEIGHT {
        for x in 0..WIDTH {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            if pixel.green() > pixel.red() && pixel.green() > pixel.blue() {
                min_x = min_x.min(x);
                max_x = max_x.max(x);
                min_y = min_y.min(y);
                max_y = max_y.max(y);
                darkest_green = darkest_green.min(pixel.green());
            }
        }
    }
    assert!(min_x <= max_x, "short stroke should render some ink");
    let width = max_x - min_x + 1;
    let height = max_y - min_y + 1;
    // The old collapse drew a ~20px circle here; the fixed renderer draws a
    // floored-width line: a few px tall, wider than tall.
    assert!(
        height <= 8,
        "short stroke should stay a thin line, not a circle (height={height})"
    );
    assert!(
        width > height,
        "short stroke should be elongated, not round (width={width} height={height})"
    );
    // Canonical ink (#006400) has green=100; require getting most of the
    // way there so a near-invisible wash (high green, low coverage) fails.
    assert!(
        darkest_green <= 150,
        "short stroke should reach near-full ink opacity, not a faint wash (darkest green channel = {darkest_green})"
    );
}

/// A v1 pen of a given world width, as its own horizontal line on a page whose
/// fitted scale is small enough that the old 4px floor swallowed both pens.
fn pen_line(id: &str, width: f64, x_from: f64, x_to: f64, y: f64) -> Stroke {
    let mut style = StrokeStyle::default_solid_round_pressure();
    style.parameters.width = width;
    Stroke {
        id: id.to_string(),
        style,
        points: vec![
            StrokePoint {
                x: x_from,
                y,
                t: 0,
                pressure: None,
            },
            StrokePoint {
                x: x_to,
                y,
                t: 8,
                pressure: None,
            },
        ],
    }
}

/// A single-point v1 dot, used to fix the page bounds (and so the fitted
/// scale) without drawing through the region a pen line is measured in.
fn anchor_dot(id: &str, x: f64, y: f64) -> Stroke {
    Stroke {
        id: id.to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![StrokePoint {
            x,
            y,
            t: 0,
            pressure: None,
        }],
    }
}

/// A page spanning 1500×1000 world units fits at scale ≈ 0.136, where a 1-unit
/// pen is 0.14 device px and a 32-unit pen is 4.35. Under the old 4px floor the
/// thin pen was lifted to 4.0 and the thick one drew at 4.35 — a 0.35px
/// difference, which is why a mixed-weight page looked uniform. Each pen gets
/// its own x range so a sampled column crosses exactly one of them.
fn mixed_weight_page() -> Vec<Stroke> {
    vec![
        anchor_dot("anchor_origin", 0.0, 0.0),
        anchor_dot("anchor_far", 1500.0, 1000.0),
        pen_line("thin", 1.0, 100.0, 600.0, 400.0),
        pen_line("thick", 32.0, 900.0, 1400.0, 700.0),
    ]
}

/// The card's headline: at a dense page's fitted scale, a thin pen and a thick
/// pen must render at visibly different widths instead of collapsing onto the
/// floor. Fails on the 4px-floor renderer, where both measure the same.
#[test]
fn mixed_pen_weights_stay_distinguishable_at_preview_scale() {
    let pixmap = rendered(Paper::None, &mixed_weight_page());
    // Columns inside each line's own x range: world 350 and 1150 mapped
    // through the same fitted transform `render` derives (scale ≈ 0.136,
    // offsets 18 and 12).
    let thin = column_thickness(&pixmap, 66);
    let thick = column_thickness(&pixmap, 174);
    assert!(thin > 0, "the thin pen should render at all");
    assert!(
        thick >= thin + 2,
        "thick pen must read as heavier than the thin one: thin={thin}px thick={thick}px"
    );
}

/// The floor is now one delivered pixel, which is only legible because the ink
/// is rasterized supersampled and averaged down. Rasterized at 1× the same
/// stroke would land as two half-coverage pixels — the "faint wash" artefact
/// iteration 21 had to fix once already — so this pins the coverage, not just
/// the presence, of a floored stroke.
#[test]
fn floored_stroke_renders_as_solid_ink_not_a_wash() {
    let pixmap = rendered(Paper::None, &mixed_weight_page());
    let mut darkest_green = 255u8;
    let mut thickest = 0;
    for x in 40..100 {
        let thickness = column_thickness(&pixmap, x);
        if thickness == 0 {
            continue;
        }
        thickest = thickest.max(thickness);
        for y in 0..HEIGHT {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            if pixel.green() > pixel.red() && pixel.green() > pixel.blue() {
                darkest_green = darkest_green.min(pixel.green());
            }
        }
    }
    // Canonical ink (#006400) has green=100; the same threshold the dense-page
    // regression uses for "not a faint wash".
    assert!(
        darkest_green <= 150,
        "a floored stroke should reach near-full ink opacity (darkest green = {darkest_green})"
    );
    assert!(
        thickest <= 3,
        "a floored stroke should stay about a pixel wide, not spread (thickest = {thickest}px)"
    );
}

/// Darkest green channel seen in a device-x band, across the full height.
fn darkest_green_in_band(pixmap: &Pixmap, from_x: u32, to_x: u32) -> u8 {
    let mut darkest = 255u8;
    for x in from_x..to_x {
        for y in 0..HEIGHT {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            if pixel.green() > pixel.red() && pixel.green() > pixel.blue() {
                darkest = darkest.min(pixel.green());
            }
        }
    }
    darkest
}

/// The v2 (pressure) counterpart to the wash test above, and the one the floor
/// drop actually changed: Android's pen writes v2 by default, and
/// `render_pressure_stroke` lifts a stroke's *full-pressure* width to the floor
/// rather than each segment, so lighter pressure renders sub-pixel by design.
///
/// Pins both ends of that on a dense page (fitted scale ≈ 0.136, where a 4-unit
/// pen is 0.54 device px and the floor is doing all the work): the full-pressure
/// end stays meaningfully inked, and light pressure stays visibly lighter — the
/// variation this card exists to preserve.
///
/// The absolute darkness of a floored stroke is deliberately bounded loosely.
/// A 1px line centred on a pixel boundary splits its coverage across two rows
/// whatever the supersample factor, so how dark it lands depends on sub-pixel
/// phase, not on rendering quality; pinning it tightly would pin the fixture's
/// geometry rather than the behaviour. The *difference* between the ends is the
/// invariant worth holding.
#[test]
fn pressure_variation_survives_at_dense_scale() {
    let samples = 41;
    let ramp = Stroke {
        id: "ramp".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: (0..samples)
            .map(|i| {
                let fraction = i as f64 / (samples - 1) as f64;
                StrokePoint {
                    x: 200.0 + fraction * 1100.0,
                    y: 500.0,
                    t: i as i64,
                    pressure: Some(fraction),
                }
            })
            .collect(),
    };
    let pixmap = rendered(
        Paper::None,
        &[
            anchor_dot("anchor_origin", 0.0, 0.0),
            anchor_dot("anchor_far", 1500.0, 1000.0),
            ramp,
        ],
    );

    // Bands inside each end of the ramp, clear of both corner anchors.
    let light = darkest_green_in_band(&pixmap, 40, 70);
    let heavy = darkest_green_in_band(&pixmap, 170, 200);
    // Canonical ink (#006400) is green=100 at full coverage, white is 255.
    assert!(
        heavy <= 190,
        "the full-pressure end should stay meaningfully inked (darkest green = {heavy})"
    );
    assert!(
        light >= heavy + 20,
        "light pressure must stay visibly lighter than full pressure: light={light} heavy={heavy}"
    );
}

/// Supersampling must not shrink the paper grain: each grain cell is painted as
/// a `SUPERSAMPLE`-square block, so the delivered image keeps the tile's own
/// period — the constant on-screen size `draw_paper_texture` promises.
#[test]
fn grain_period_survives_the_downsample() {
    let mut pixmap =
        Pixmap::new(WIDTH * SUPERSAMPLE, HEIGHT * SUPERSAMPLE).expect("pixmap should allocate");
    pixmap.fill(Color::WHITE);
    draw_paper_texture(&mut pixmap, Paper::RuledNarrow);
    let delivered = downsample(&pixmap).expect("downsample should allocate");

    let period = protocol::PAPER_TEXTURE_TILE_SIZE as u32;
    let mut grained = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH - period {
            let here = delivered.pixel(x, y).expect("pixel should exist");
            let next = delivered.pixel(x + period, y).expect("pixel should exist");
            assert_eq!(
                (here.red(), here.green(), here.blue()),
                (next.red(), next.green(), next.blue()),
                "grain period changed at ({x}, {y})"
            );
            if here.red() != 255 {
                grained += 1;
            }
        }
    }
    assert!(grained > 500, "grain should reach the delivered image");
}

/// A point carrying no pressure rasterizes at the same nib width as one at full
/// pressure — the pressure model only *narrows* below the preset. This is what
/// made the v1 → v2 migration lossless: v1 ink has no pressure anywhere, so it
/// still draws at the constant preset width its own nib had.
#[test]
fn pressureless_point_matches_full_pressure_width() {
    let dot_span = |id: &str, pressure: Option<f64>| {
        let bytes = render(
            Paper::None,
            &[Stroke {
                id: id.to_string(),
                style: StrokeStyle::default_solid_round_pressure(),
                points: vec![StrokePoint {
                    x: 50.0,
                    y: 50.0,
                    t: 0,
                    pressure,
                }],
            }],
        )
        .expect("thumbnail should render");
        let pm = Pixmap::decode_png(&bytes).expect("decode");
        let (min_x, max_x, _, _) = ink_bounds(&pm);
        max_x - min_x + 1
    };
    let full = dot_span("full_pressure", Some(1.0));
    let absent = dot_span("migrated", None);
    assert!(
        full.abs_diff(absent) <= 1,
        "full-pressure dot {full}px should match pressureless dot {absent}px"
    );
}

/// A skipped (invalid) stroke far off-canvas must not stretch the bounding
/// box and shrink the valid ink that is actually drawn.
#[test]
fn invalid_strokes_excluded_from_thumbnail_bounds() {
    let valid = Stroke {
        id: "valid".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![
            StrokePoint {
                x: 0.0,
                y: 0.0,
                t: 0,
                pressure: None,
            },
            StrokePoint {
                x: 100.0,
                y: 60.0,
                t: 5,
                pressure: None,
            },
        ],
    };
    // The retired v1 style version => rejected by stroke.validate(), skipped.
    // Were it not skipped it would drag the fitted bounds out to x=5100 and
    // shrink everything else to nothing.
    let far_invalid = Stroke {
        id: "far_invalid".to_string(),
        style: StrokeStyle {
            style_version: 1,
            ..StrokeStyle::default_solid_round_pressure()
        },
        points: vec![
            StrokePoint {
                x: 5000.0,
                y: 5000.0,
                t: 0,
                pressure: None,
            },
            StrokePoint {
                x: 5100.0,
                y: 5100.0,
                t: 5,
                pressure: None,
            },
        ],
    };
    let span = |strokes: &[Stroke]| {
        let bytes = render(Paper::None, strokes).expect("thumbnail should render");
        let pixmap = Pixmap::decode_png(&bytes).expect("thumbnail should decode");
        let (min_x, max_x, _, _) = ink_bounds(&pixmap);
        max_x - min_x + 1
    };
    let with_far = span(&[valid.clone(), far_invalid]);
    let only_valid = span(&[valid]);
    assert!(
        with_far.abs_diff(only_valid) <= 2,
        "far invalid stroke rescaled the valid ink: {with_far} vs {only_valid}"
    );
}

/// A stroke mixing pressured and bare points is valid and renders (the bare one
/// at full width); a stroke on the retired v1 style version is rejected and
/// skipped.
#[test]
fn rejects_the_retired_v1_style_but_renders_mixed_pressure() {
    let out = render(
        Paper::None,
        &[
            Stroke {
                id: "retired_v1".to_string(),
                style: StrokeStyle {
                    style_version: 1,
                    ..StrokeStyle::default_solid_round_pressure()
                },
                points: vec![
                    StrokePoint {
                        x: 0.0,
                        y: 0.0,
                        t: 0,
                        pressure: None,
                    },
                    StrokePoint {
                        x: 40.0,
                        y: 40.0,
                        t: 5,
                        pressure: None,
                    },
                ],
            },
            Stroke {
                id: "mixed_pressure".to_string(),
                style: StrokeStyle::default_solid_round_pressure(),
                points: vec![
                    StrokePoint {
                        x: 60.0,
                        y: 10.0,
                        t: 0,
                        pressure: Some(0.2),
                    },
                    StrokePoint {
                        x: 120.0,
                        y: 60.0,
                        t: 5,
                        pressure: None,
                    },
                ],
            },
        ],
    )
    .expect("thumbnail should render");
    assert_eq!(&out[..8], b"\x89PNG\r\n\x1a\n");
    // The retired-v1 stroke is skipped; the valid mixed-pressure stroke draws.
    let pixmap = Pixmap::decode_png(&out).expect("decode");
    let (min_x, max_x, min_y, max_y) = ink_bounds(&pixmap);
    assert!(
        min_x <= max_x && min_y <= max_y,
        "mixed-pressure stroke should be drawn"
    );
}

// A fixed page of pressure-free ink (multi-point stroke + a dot) whose
// rasterization is pinned as a golden. This is the shape all migrated v1 ink
// has, so the golden is what stops that ink silently drifting.
fn canonical_pressureless_page() -> Vec<Stroke> {
    vec![
        Stroke {
            id: "line".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![
                StrokePoint {
                    x: 10.0,
                    y: 20.0,
                    t: 0,
                    pressure: None,
                },
                StrokePoint {
                    x: 120.0,
                    y: 90.0,
                    t: 8,
                    pressure: None,
                },
                StrokePoint {
                    x: 220.0,
                    y: 30.0,
                    t: 16,
                    pressure: None,
                },
            ],
        },
        Stroke {
            id: "dot".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![StrokePoint {
                x: 180.0,
                y: 110.0,
                t: 0,
                pressure: None,
            }],
        },
    ]
}

const PRESSURELESS_GOLDEN_PATH: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/testdata/pressureless_canonical_thumbnail.png"
);

/// Pressure-free rasterization must stay byte-identical. Compares decoded RGBA
/// pixels (robust to PNG encoder differences) against the committed golden.
#[test]
fn pressureless_thumbnail_matches_golden() {
    let bytes =
        render(Paper::None, &canonical_pressureless_page()).expect("thumbnail should render");
    let rendered = Pixmap::decode_png(&bytes).expect("rendered thumbnail should decode");
    let golden_bytes = std::fs::read(PRESSURELESS_GOLDEN_PATH)
        .expect("golden present; regenerate with `--ignored regenerate_pressureless_golden`");
    let golden = Pixmap::decode_png(&golden_bytes).expect("golden should decode");
    assert_eq!(
        (rendered.width(), rendered.height()),
        (golden.width(), golden.height())
    );
    assert_eq!(
        rendered.data(),
        golden.data(),
        "pressure-free thumbnail rasterization drifted from the committed golden"
    );
}

/// Rewrites the committed golden. Ignored by default; run with
/// `cargo test -p server --lib regenerate_pressureless_golden -- --ignored`
/// after an intentional rendering change (review the image diff before
/// committing).
#[test]
#[ignore = "regenerates the committed pressure-free golden image"]
fn regenerate_pressureless_golden() {
    let bytes =
        render(Paper::None, &canonical_pressureless_page()).expect("thumbnail should render");
    std::fs::write(PRESSURELESS_GOLDEN_PATH, bytes).expect("golden should be writable");
}

// ---- Paper ----------------------------------------------------------

const RULED_GOLDEN_PATH: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/testdata/ruled_margin_narrow_thumbnail.png"
);

/// A page whose fitted viewport reaches past `MARGIN_X`, so the margin is
/// actually in frame. `canonical_pressureless_page` spans only x 10..220 and fits to a
/// viewport ending near x 232 — fine for the ink goldens it exists for, but
/// with the margin now at 288 it would silently exercise none of the margin
/// behaviour these tests are about.
fn margin_reaching_page() -> Vec<Stroke> {
    vec![
        Stroke {
            id: "wide_line".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![
                StrokePoint {
                    x: 0.0,
                    y: 0.0,
                    t: 0,
                    pressure: None,
                },
                StrokePoint {
                    x: 300.0,
                    y: 240.0,
                    t: 8,
                    pressure: None,
                },
                StrokePoint {
                    x: 600.0,
                    y: 60.0,
                    t: 16,
                    pressure: None,
                },
            ],
        },
        Stroke {
            id: "wide_dot".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: vec![StrokePoint {
                x: 460.0,
                y: 290.0,
                t: 0,
                pressure: None,
            }],
        },
    ]
}

/// Rule/grid pixels blend toward white, which preserves their `b > g > r`
/// channel ordering — and that ordering is disjoint from the green-dominant
/// ink classifier.
fn is_rule_pixel(pixel: PremultipliedColorU8) -> bool {
    pixel.blue() > pixel.green() && pixel.green() > pixel.red()
}

/// Margin pixels blend toward white preserving `r > g` and `r > b`.
fn is_margin_pixel(pixel: PremultipliedColorU8) -> bool {
    pixel.red() > pixel.green() && pixel.red() > pixel.blue()
}

fn count_pixels(pixmap: &Pixmap, predicate: impl Fn(PremultipliedColorU8) -> bool) -> u32 {
    let mut count = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            if predicate(pixmap.pixel(x, y).expect("pixel should exist")) {
                count += 1;
            }
        }
    }
    count
}

fn rendered(paper: Paper, strokes: &[Stroke]) -> Pixmap {
    let bytes = render(paper, strokes).expect("thumbnail should render");
    Pixmap::decode_png(&bytes).expect("thumbnail should decode")
}

/// Paper rasterization is pinned as its own golden, so a drift in the mark
/// geometry, colours or width floor cannot slip through unnoticed.
#[test]
fn ruled_margin_narrow_thumbnail_matches_golden() {
    let bytes =
        render(Paper::RuledMarginNarrow, &margin_reaching_page()).expect("thumbnail should render");
    let rendered = Pixmap::decode_png(&bytes).expect("rendered thumbnail should decode");
    let golden_bytes = std::fs::read(RULED_GOLDEN_PATH).expect(
        "ruled golden present; regenerate with `--ignored regenerate_ruled_margin_narrow_golden`",
    );
    let golden = Pixmap::decode_png(&golden_bytes).expect("golden should decode");
    assert_eq!(
        (rendered.width(), rendered.height()),
        (golden.width(), golden.height())
    );
    assert_eq!(
        rendered.data(),
        golden.data(),
        "ruled paper rasterization drifted from the committed golden"
    );
}

#[test]
#[ignore = "regenerates the committed ruled paper golden image"]
fn regenerate_ruled_margin_narrow_golden() {
    let bytes =
        render(Paper::RuledMarginNarrow, &margin_reaching_page()).expect("thumbnail should render");
    std::fs::write(RULED_GOLDEN_PATH, bytes).expect("golden should be writable");
}

/// Every paper family actually reaches the pixmap at thumbnail scale, and
/// only the margin papers paint a margin.
#[test]
fn every_paper_draws_and_only_margin_papers_paint_a_margin() {
    for paper in Paper::ALL {
        let pixmap = rendered(paper, &margin_reaching_page());
        let rules = count_pixels(&pixmap, is_rule_pixel);
        let margin = count_pixels(&pixmap, is_margin_pixel);
        if paper == Paper::None {
            assert_eq!(rules, 0, "blank paper draws no rules");
            assert_eq!(margin, 0, "blank paper draws no margin");
            continue;
        }
        assert!(rules > 0, "{} drew no rules", paper.wire_value());
        if paper.has_margin() {
            assert!(margin > 0, "{} drew no margin", paper.wire_value());
        } else {
            assert_eq!(margin, 0, "{} should have no margin", paper.wire_value());
        }
    }
}

/// The grain reaches the pixmap, stays neutral, and stays subtle.
///
/// Neutrality is the load-bearing part: the grain touches roughly a quarter
/// of every pixel on the surface, so a colour cast would be picked up by the
/// rule and margin classifiers everywhere and quietly invalidate every other
/// paper assertion in this file.
#[test]
fn texture_covers_the_surface_without_tinting_it() {
    // Exercised in isolation, so antialiased rule edges cannot be mistaken
    // for grain — and on a supersampled surface, which is the only size
    // `render` ever paints the grain onto.
    let mut pixmap =
        Pixmap::new(WIDTH * SUPERSAMPLE, HEIGHT * SUPERSAMPLE).expect("pixmap should allocate");
    pixmap.fill(Color::WHITE);
    draw_paper_texture(&mut pixmap, Paper::RuledNarrow);

    let mut grain = 0;
    for y in 0..HEIGHT * SUPERSAMPLE {
        for x in 0..WIDTH * SUPERSAMPLE {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            let (red, green, blue) = (pixel.red(), pixel.green(), pixel.blue());
            if (red, green, blue) == (255, 255, 255) {
                continue;
            }
            grain += 1;
            assert_eq!(red, green, "grain must stay neutral at ({x}, {y})");
            assert_eq!(green, blue, "grain must stay neutral at ({x}, {y})");
            assert!(
                red >= 240,
                "grain must stay subtle, got {red} at ({x}, {y})"
            );
            assert!(!is_rule_pixel(pixel) && !is_margin_pixel(pixel));
        }
    }
    assert!(
        grain > 500,
        "grain should cover the surface, got {grain} cells"
    );

    // A blank page is left completely untouched.
    let mut blank =
        Pixmap::new(WIDTH * SUPERSAMPLE, HEIGHT * SUPERSAMPLE).expect("pixmap should allocate");
    blank.fill(Color::WHITE);
    draw_paper_texture(&mut blank, Paper::None);
    for y in 0..HEIGHT * SUPERSAMPLE {
        for x in 0..WIDTH * SUPERSAMPLE {
            let pixel = blank.pixel(x, y).expect("pixel should exist");
            assert_eq!(
                (pixel.red(), pixel.green(), pixel.blue()),
                (255, 255, 255),
                "Paper::None must stay ungrained"
            );
        }
    }

    // And `render` really applies it — counting only strictly neutral
    // near-white pixels, which an antialiased (bluish) rule edge never is.
    let full = rendered(Paper::RuledNarrow, &margin_reaching_page());
    let mut neutral = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let pixel = full.pixel(x, y).expect("pixel should exist");
            let (red, green, blue) = (pixel.red(), pixel.green(), pixel.blue());
            if red == green && green == blue && (240..255).contains(&red) {
                neutral += 1;
            }
        }
    }
    assert!(
        neutral > 500,
        "render should lay the grain, got {neutral} cells"
    );
}

/// Paper goes behind the ink: every fully-covered ink pixel (the stroke
/// centreline, painted at the canonical colour with no blending) must be
/// byte-identical with and without paper.
///
/// Antialiased stroke *edges* are deliberately excluded — those are partial
/// coverage, so paper legitimately shows through them. That is what "behind"
/// means; if paper were drawn on top, the opaque core would change too.
#[test]
fn paper_never_overpaints_ink() {
    const INK: (u8, u8, u8) = (0x00, 0x64, 0x00);
    let blank = rendered(Paper::None, &canonical_pressureless_page());
    let ruled = rendered(Paper::SquaredSmall, &canonical_pressureless_page());
    let mut core_pixels = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let before = blank.pixel(x, y).expect("pixel should exist");
            if (before.red(), before.green(), before.blue()) != INK {
                continue;
            }
            core_pixels += 1;
            let after = ruled.pixel(x, y).expect("pixel should exist");
            assert_eq!(
                (after.red(), after.green(), after.blue()),
                INK,
                "paper overpainted the ink core at ({x}, {y})"
            );
        }
    }
    assert!(
        core_pixels > 100,
        "the fixture page should contain a solid ink core to compare"
    );
}

/// Zoomed far out, a fine paper is culled rather than aliased into a wash.
/// A page 3000 world units wide fits at ~0.045 device px per unit, well
/// under the 4-px-pitch threshold for 32-unit squares.
#[test]
fn dense_scale_culls_paper_instead_of_aliasing() {
    let sprawling = vec![Stroke {
        id: "wide".to_string(),
        style: StrokeStyle::default_solid_round_pressure(),
        points: vec![
            StrokePoint {
                x: 0.0,
                y: 0.0,
                t: 0,
                pressure: None,
            },
            StrokePoint {
                x: 6000.0,
                y: 4000.0,
                t: 10,
                pressure: None,
            },
        ],
    }];
    let pixmap = rendered(Paper::SquaredSmall, &sprawling);
    assert_eq!(
        count_pixels(&pixmap, is_rule_pixel),
        0,
        "fine paper should be culled at this scale, not aliased"
    );
    // …while the never-culled margin of a margin paper still shows.
    let pixmap = rendered(Paper::RuledMarginNarrow, &sprawling);
    assert_eq!(count_pixels(&pixmap, is_rule_pixel), 0, "rules culled");
    assert!(
        count_pixels(&pixmap, is_margin_pixel) > 0,
        "a single margin line has no pitch to alias against and is never culled"
    );
}

/// The paper width floor is its own 1 px, not the thumbnail ink floor
/// ([`MIN_THUMBNAIL_STROKE_WIDTH`]): if that floor leaked, each rule would
/// be a multi-px band instead of a hairline.
#[test]
fn paper_runs_stay_hairline_thin() {
    let pixmap = rendered(Paper::RuledNarrow, &canonical_pressureless_page());
    let mut widest = 0;
    for x in 0..WIDTH {
        let mut run = 0;
        for y in 0..HEIGHT {
            if is_rule_pixel(pixmap.pixel(x, y).expect("pixel should exist")) {
                run += 1;
                widest = widest.max(run);
            } else {
                run = 0;
            }
        }
    }
    assert!(widest > 0, "rules should be drawn at all");
    assert!(
        widest <= 3,
        "rule runs are {widest}px — the thumbnail ink floor leaked into paper"
    );
}

/// A page whose ink is all erased still produces a plain white thumbnail:
/// no paper-only preview, and — critically — the enumeration terminates
/// instead of walking the ±INFINITY viewport the bounds fold would yield.
#[test]
fn inkless_page_renders_blank_white_and_terminates() {
    for strokes in [
        Vec::new(),
        vec![Stroke {
            id: "empty".to_string(),
            style: StrokeStyle::default_solid_round_pressure(),
            points: Vec::new(),
        }],
    ] {
        let pixmap = rendered(Paper::SquaredSmall, &strokes);
        assert_eq!(count_pixels(&pixmap, is_rule_pixel), 0);
        assert_eq!(count_pixels(&pixmap, is_margin_pixel), 0);
        for y in 0..HEIGHT {
            for x in 0..WIDTH {
                let pixel = pixmap.pixel(x, y).expect("pixel should exist");
                assert_eq!(
                    (pixel.red(), pixel.green(), pixel.blue()),
                    (255, 255, 255),
                    "inkless page should be blank white at ({x}, {y})"
                );
            }
        }
    }
}

#[tokio::test]
async fn cleanup_failure_is_non_fatal() {
    let pool = PgPoolOptions::new()
        .connect_lazy("postgresql://localhost/sovereign_notes")
        .expect("test pool URL should parse");
    pool.close().await;

    cleanup_best_effort(&pool, "page_cleanup_failure").await;
}

fn ink_bounds(pixmap: &Pixmap) -> (u32, u32, u32, u32) {
    let mut min_x = WIDTH;
    let mut max_x = 0;
    let mut min_y = HEIGHT;
    let mut max_y = 0;
    for y in 0..HEIGHT {
        for x in 0..WIDTH {
            let pixel = pixmap.pixel(x, y).expect("pixel should exist");
            if pixel.green() > pixel.red() && pixel.green() > pixel.blue() {
                min_x = min_x.min(x);
                max_x = max_x.max(x);
                min_y = min_y.min(y);
                max_y = max_y.max(y);
            }
        }
    }
    assert!(min_x <= max_x, "thumbnail should contain canonical ink");
    assert!(min_y <= max_y, "thumbnail should contain canonical ink");
    (min_x, max_x, min_y, max_y)
}
