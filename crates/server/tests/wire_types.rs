//! Wire types stop at the shims (#404, agent-shared `api-versioning` §4).
//!
//! The `protocol` crate is one protocol version's wire definition. A version's
//! shim (`src/api/`) is where its types belong; everything behind the shims is
//! shared by every version, so a wire type used there is a type the shims
//! **pass through untranslated** — legitimate only while that type is the same
//! in every served version.
//!
//! This test is the mechanical half of that rule. It reads the server's
//! source and fails when code outside `src/api/` names a `protocol` item that
//! is not in [`PASSED_THROUGH`] — and when the list names one nothing uses, so
//! it cannot rot into a list of everything.
//!
//! **Adding to the list is a decision, not a fix.** A new entry says "this
//! type is identical in every served version and expected to stay so". When a
//! new version changes a listed type, the entry goes: the shared code gets a
//! core type of its own and each shim translates to and from it.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

/// The `protocol` items the code behind the shims may name.
const PASSED_THROUGH: &[&str] = &[
    // ---- Not wire types of any version ----
    // The handshake and the version-not-served error: unversioned by contract.
    "versioning",
    // Paper and ink geometry the thumbnail renderer shares with the clients.
    "MIN_PAPER_MARK_DEVICE_WIDTH",
    "PAPER_TEXTURE_COLOR_RGB",
    "PAPER_TEXTURE_TILE_SIZE",
    "PaperMarkKind",
    "WorldViewport",
    "paper_has_texture",
    "paper_mark_device_width",
    "paper_texture_tile",
    "visit_paper_marks",
    // Transport conventions, not messages.
    "PROTOCOL_VERSION",
    "REQUEST_ID_HEADER",
    "is_page_id",
    // ---- Wire types of protocol 10, passed through ----
    "CreatePageRequest",
    "DrawingSettings",
    "DrawingSettingsUpdate",
    "FORBIDDEN_ERROR",
    "HealthResponse",
    "LibraryEvent",
    "ListPagesResponse",
    "MeResponse",
    "PAGE_DELETED_ERROR",
    "PEN_TOOL_ID",
    "PageClientMessage",
    "PageIds",
    "PageReplay",
    "PageResponse",
    "PageServerMessage",
    "PageSummary",
    "Paper",
    "RealtimeTicketResponse",
    "Stroke",
    "StrokeBatch",
    "StrokePoint",
    "StrokeStyle",
    "TelemetryConfigResponse",
    "ThumbnailMetadata",
    "TombstoneBatch",
    "ToolPreset",
];

fn source_files(dir: &Path, out: &mut Vec<PathBuf>) {
    for entry in fs::read_dir(dir).expect("source directory should be listable") {
        let path = entry.expect("directory entry").path();
        if path.is_dir() {
            source_files(&path, out);
        } else if path.extension().is_some_and(|ext| ext == "rs") {
            out.push(path);
        }
    }
}

fn is_identifier(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'_'
}

/// Every item `source` reaches through `protocol::` — `protocol::Paper`,
/// `use protocol::{A, B}`, `protocol::versioning::X` (as `versioning`).
fn protocol_items(source: &str) -> BTreeSet<String> {
    const PATH: &str = "protocol::";
    let mut items = BTreeSet::new();
    let mut rest = source;
    while let Some(at) = rest.find(PATH) {
        let preceded_by_identifier = rest[..at].bytes().next_back().is_some_and(is_identifier);
        rest = &rest[at + PATH.len()..];
        if preceded_by_identifier {
            // `sovereign_protocol::…` and the like: another path entirely.
            continue;
        }
        if let Some(group) = rest.strip_prefix('{') {
            let end = group.find('}').expect("a `use protocol::{` list closes");
            items.extend(
                group[..end]
                    .split(',')
                    .map(|item| item.split_whitespace().next().unwrap_or_default())
                    .filter(|item| !item.is_empty())
                    .map(|item| item.split("::").next().unwrap_or(item).to_string()),
            );
        } else {
            let end = rest
                .bytes()
                .position(|byte| !is_identifier(byte))
                .unwrap_or(rest.len());
            if end > 0 {
                items.insert(rest[..end].to_string());
            }
        }
    }
    items
}

#[test]
fn code_behind_the_shims_names_only_the_passed_through_wire_types() {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let shims = src.join("api");
    let mut files = Vec::new();
    source_files(&src, &mut files);

    let mut used: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    for file in files.iter().filter(|file| !file.starts_with(&shims)) {
        let source = fs::read_to_string(file).expect("source file should be readable");
        let name = file
            .strip_prefix(&src)
            .expect("under src")
            .display()
            .to_string();
        for item in protocol_items(&source) {
            used.entry(item).or_default().insert(name.clone());
        }
    }

    let allowed: BTreeSet<&str> = PASSED_THROUGH.iter().copied().collect();
    let not_allowed: Vec<String> = used
        .iter()
        .filter(|(item, _)| !allowed.contains(item.as_str()))
        .map(|(item, files)| format!("protocol::{item} in {files:?}"))
        .collect();
    assert!(
        not_allowed.is_empty(),
        "wire types used behind the shims without being passed through \
         (see this file's header before adding them to PASSED_THROUGH):\n{}",
        not_allowed.join("\n")
    );

    let unused: Vec<&&str> = PASSED_THROUGH
        .iter()
        .filter(|item| !used.contains_key(**item))
        .collect();
    assert!(
        unused.is_empty(),
        "PASSED_THROUGH names items nothing behind the shims uses; remove them: {unused:?}"
    );
}

#[test]
fn the_scanner_reads_each_way_an_item_is_named() {
    let found = protocol_items(
        "use protocol::{\n    LibraryEvent, PageSummary as Summary,\n    versioning::HANDSHAKE_PATH,\n};\n\
         use protocol::Paper;\n\
         let x = protocol::is_page_id(id);\n\
         let y = protocol::versioning::route_version(path);\n\
         let z = sovereign_protocol::Other;\n\
         /// [`protocol::PROTOCOL_VERSION`]\n",
    );
    let expected: BTreeSet<String> = [
        "LibraryEvent",
        "PageSummary",
        "versioning",
        "Paper",
        "is_page_id",
        "PROTOCOL_VERSION",
    ]
    .into_iter()
    .map(str::to_string)
    .collect();
    assert_eq!(found, expected);
}
