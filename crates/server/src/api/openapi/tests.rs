//! The OpenAPI contract's gates (#165).
//!
//! - **Drift**: the documents pinned in `contracts/openapi/` are what this
//!   build generates. A change to a route, a handler's annotation or a wire
//!   type shows up as a diff of the version's document, which is the review
//!   prompt for `api-versioning` §3: does that change need a new version?
//!   Regenerate with `UPDATE_OPENAPI=1 cargo test -p server openapi`.
//! - **Well-formed**: each document is structurally sound OpenAPI 3.1.
//! - **True**: what a document says is checked against the running router and
//!   against the golden fixtures, not just against itself.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use axum::Router;
use axum::body::{Body, to_bytes};
use axum::http::{Method, Request, StatusCode, header};
use protocol::versioning::{HANDSHAKE_PATH, VersionNotServed, version_root};
use serde_json::{Value, json};
use tower::util::ServiceExt;

use super::{UNVERSIONED_PATH, VERSION_DOCUMENTS_ROOT, for_version, to_json, unversioned};
use crate::AppState;
use crate::api::tests::{OPERATIONS, TEST_VERSION};
use crate::api::{Version, served_versions};

const METHODS: [&str; 8] = [
    "get", "put", "post", "delete", "options", "head", "patch", "trace",
];

fn repo_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../..")
}

fn pinned_dir() -> PathBuf {
    repo_root().join("contracts/openapi")
}

fn unversioned_document() -> String {
    to_json(&unversioned(crate::outside_versions_document()))
}

fn parsed(document: &str) -> Value {
    serde_json::from_str(document).expect("a document is JSON")
}

/// Every document this build serves, by the file name it is pinned under.
fn generated() -> BTreeMap<String, String> {
    let mut documents = BTreeMap::from([("unversioned.json".to_string(), unversioned_document())]);
    for version in served_versions() {
        documents.insert(
            format!("{}.json", version.name),
            to_json(&for_version(&version)),
        );
    }
    documents
}

/// `(method, path, operation)` for every operation in `document`.
fn operations(document: &Value) -> Vec<(String, String, Value)> {
    let mut found = Vec::new();
    let paths = document["paths"].as_object().expect("paths is an object");
    for (path, item) in paths {
        for (key, operation) in item.as_object().expect("a path item is an object") {
            assert!(
                METHODS.contains(&key.as_str()),
                "{path} has the member `{key}`, which the checks here do not read"
            );
            found.push((key.to_uppercase(), path.clone(), operation.clone()));
        }
    }
    found
}

/// `path` with a value in place of each template, as a request can name it.
fn concrete(path: &str) -> String {
    path.replace("{page_id}", "page_1")
        .replace("{source_seq}", "1")
        .replace("{document}", "v10.json")
}

fn router_with_test_version() -> Router {
    let mut versions = vec![TEST_VERSION];
    versions.extend(served_versions());
    // Asset links are configured, as they are wherever the Android app is
    // served: unset, the documented route answers its documented `404`, which
    // would be indistinguishable here from not being routed at all.
    let state = AppState {
        assetlinks_json: Some("[]".into()),
        ..AppState::for_tests()
    };
    crate::router_serving(state, None, versions)
}

async fn send(request: Request<Body>) -> (StatusCode, Option<String>, Vec<u8>) {
    let response = router_with_test_version()
        .oneshot(request)
        .await
        .expect("request should be answered");
    let status = response.status();
    let content_type = response
        .headers()
        .get(header::CONTENT_TYPE)
        .map(|value| value.to_str().expect("ascii content type").to_string());
    let body = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("body should be readable");
    (status, content_type, body.to_vec())
}

async fn get(uri: &str) -> (StatusCode, Option<String>, Vec<u8>) {
    send(
        Request::builder()
            .uri(uri)
            .body(Body::empty())
            .expect("request should build"),
    )
    .await
}

/// A caller with no credentials.
async fn call_without_credentials(method: &str, path: &str) -> StatusCode {
    let request = Request::builder()
        .method(Method::from_bytes(method.as_bytes()).expect("an HTTP method"))
        .uri(concrete(path))
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from("{}"))
        .expect("request should build");
    send(request).await.0
}

// ---- Drift -----------------------------------------------------------------

#[test]
fn the_pinned_documents_are_what_this_build_generates() {
    let dir = pinned_dir();
    let generated = generated();

    if std::env::var_os("UPDATE_OPENAPI").is_some() {
        fs::create_dir_all(&dir).expect("contracts/openapi should be creatable");
        for (name, document) in &generated {
            fs::write(dir.join(name), document).expect("a document should be writable");
        }
    }

    for (name, document) in &generated {
        let pinned = fs::read_to_string(dir.join(name)).unwrap_or_default();
        assert!(
            pinned == *document,
            "contracts/openapi/{name} is not what the server generates. If the change to the \
             contract is intended (and, for a version's document, allowed without a new \
             version: docs/PLAN.md, Client-server version alignment), regenerate it with \
             `UPDATE_OPENAPI=1 cargo test -p server openapi` and commit the diff."
        );
    }

    // A retired version's document goes with its shim.
    let pinned: BTreeSet<String> = fs::read_dir(&dir)
        .expect("contracts/openapi should be listable")
        .map(|entry| entry.expect("directory entry").file_name())
        .map(|name| name.to_string_lossy().into_owned())
        .collect();
    let expected: BTreeSet<String> = generated.into_keys().collect();
    assert_eq!(
        pinned, expected,
        "contracts/openapi holds a document for each served version and the unversioned one, \
         and nothing else"
    );
}

/// The route tables are the documents' only source of paths, so a route added
/// with axum's own `.route(` would be served and undocumented.
#[test]
fn every_route_is_registered_through_its_documentation() {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let mut tables = vec![src.join("lib.rs")];
    for entry in fs::read_dir(src.join("api")).expect("src/api should be listable") {
        let path = entry.expect("directory entry").path();
        let is_tests = path.file_name().is_some_and(|name| name == "tests.rs");
        if path.extension().is_some_and(|ext| ext == "rs") && !is_tests {
            tables.push(path);
        }
    }
    assert!(tables.len() > 3, "the shims should have been found");

    for table in tables {
        let source = fs::read_to_string(&table).expect("source file should be readable");
        for registration in [".route(", ".route_service(", ".nest_service("] {
            assert!(
                !source.contains(registration),
                "{} registers a route with `{registration}`, which serves it without \
                 documenting it: annotate the handler with `#[utoipa::path]` and register it \
                 with `routes!`",
                table.display()
            );
        }
    }
}

// ---- Well-formed -----------------------------------------------------------

fn collect_refs(value: &Value, refs: &mut Vec<String>) {
    match value {
        Value::Object(members) => {
            for (key, member) in members {
                match member {
                    Value::String(target) if key == "$ref" => refs.push(target.clone()),
                    _ => collect_refs(member, refs),
                }
            }
        }
        Value::Array(items) => items.iter().for_each(|item| collect_refs(item, refs)),
        _ => {}
    }
}

fn templates(path: &str) -> BTreeSet<String> {
    path.split('{')
        .skip(1)
        .map(|rest| rest.split('}').next().unwrap_or_default().to_string())
        .collect()
}

fn assert_well_formed(name: &str, document: &Value) {
    assert!(
        document["openapi"]
            .as_str()
            .is_some_and(|version| version.starts_with("3.1.")),
        "{name}: an OpenAPI 3.1 document"
    );
    for member in ["title", "version", "description"] {
        assert!(
            document["info"][member]
                .as_str()
                .is_some_and(|text| !text.is_empty()),
            "{name}: info.{member}"
        );
    }

    let mut refs = Vec::new();
    collect_refs(document, &mut refs);
    for target in refs {
        let pointer = target
            .strip_prefix('#')
            .unwrap_or_else(|| panic!("{name}: `{target}` should be a local reference"));
        assert!(
            document.pointer(pointer).is_some(),
            "{name}: `{target}` resolves to nothing"
        );
    }

    let schemes = document["components"]["securitySchemes"].as_object();
    let operations = operations(document);
    assert!(!operations.is_empty(), "{name}: documents no operation");
    let mut ids = BTreeSet::new();
    for (method, path, operation) in &operations {
        let at = format!("{name}: {method} {path}");
        assert!(path.starts_with('/'), "{at}: a path starts with `/`");

        let id = operation["operationId"].as_str().unwrap_or_default();
        assert!(!id.is_empty(), "{at}: operationId");
        assert!(
            ids.insert(id.to_string()),
            "{at}: operationId `{id}` is used twice"
        );
        for member in ["summary", "description"] {
            assert!(
                operation[member]
                    .as_str()
                    .is_some_and(|text| !text.is_empty()),
                "{at}: {member}"
            );
        }

        let responses = operation["responses"].as_object();
        assert!(
            responses.is_some_and(|responses| !responses.is_empty()),
            "{at}: at least one response"
        );
        for (status, response) in responses.into_iter().flatten() {
            assert!(
                status
                    .parse::<u16>()
                    .is_ok_and(|code| (100..600).contains(&code)),
                "{at}: `{status}` is not an HTTP status"
            );
            assert!(
                response["description"]
                    .as_str()
                    .is_some_and(|text| !text.is_empty()),
                "{at}: response {status} has no description"
            );
        }

        let declared: BTreeSet<String> = operation["parameters"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|parameter| parameter["in"] == "path")
            .map(|parameter| {
                assert_eq!(
                    parameter["required"], true,
                    "{at}: a path parameter is required"
                );
                parameter["name"].as_str().unwrap_or_default().to_string()
            })
            .collect();
        assert_eq!(
            declared,
            templates(path),
            "{at}: path parameters match the template"
        );

        for requirement in operation["security"].as_array().into_iter().flatten() {
            for scheme in requirement
                .as_object()
                .expect("a security requirement")
                .keys()
            {
                assert!(
                    schemes.is_some_and(|schemes| schemes.contains_key(scheme)),
                    "{at}: security scheme `{scheme}` is not defined"
                );
            }
        }
    }
}

#[test]
fn every_document_is_well_formed_openapi() {
    for (name, document) in generated() {
        assert_well_formed(&name, &parsed(&document));
    }
    // The shape a deprecated version's document takes, too.
    assert_well_formed("v9000.json", &parsed(&to_json(&for_version(&TEST_VERSION))));
}

// ---- True: against the router ----------------------------------------------

fn version_documents() -> Vec<(Version, Value)> {
    let mut versions = vec![TEST_VERSION];
    versions.extend(served_versions());
    versions
        .into_iter()
        .map(|version| (version, parsed(&to_json(&for_version(&version)))))
        .collect()
}

/// The document and the hand-kept list the versioning tests route by
/// (`api/tests.rs`) name the same operations: neither can gain or lose one
/// without the other.
#[test]
fn a_versions_document_lists_exactly_the_operations_the_version_owns() {
    let expected: BTreeSet<(String, String)> = OPERATIONS
        .iter()
        .map(|(method, operation)| (method.to_string(), operation.to_string()))
        .collect();

    for (version, document) in version_documents() {
        let root = version_root(version.name);
        let documented: BTreeSet<(String, String)> = operations(&document)
            .into_iter()
            .map(|(method, path, _)| {
                let operation = path.strip_prefix(&root).unwrap_or_else(|| {
                    panic!("{}: `{path}` is outside the version's root", version.name)
                });
                (method, concrete(operation))
            })
            .collect();
        assert_eq!(documented, expected, "{}", version.name);
        assert_eq!(document["info"]["version"], version.name);
    }
}

#[tokio::test]
async fn every_documented_operation_is_routed() {
    let mut documents: Vec<Value> = version_documents()
        .into_iter()
        .map(|(_, document)| document)
        .collect();
    documents.push(parsed(&unversioned_document()));

    for document in documents {
        for (method, path, _) in operations(&document) {
            let status = call_without_credentials(&method, &path).await;
            assert!(
                !matches!(
                    status,
                    StatusCode::NOT_FOUND
                        | StatusCode::METHOD_NOT_ALLOWED
                        | StatusCode::UPGRADE_REQUIRED
                ),
                "{method} {path} is documented but answered {status}"
            );
        }
    }
}

/// What a document says about credentials is what the server enforces: an
/// operation that declares them refuses a caller with none, and one that
/// declares none never does.
#[tokio::test]
async fn an_operation_declares_credentials_exactly_when_the_server_demands_them() {
    let mut documents: Vec<Value> = version_documents()
        .into_iter()
        .map(|(_, document)| document)
        .collect();
    documents.push(parsed(&unversioned_document()));

    let (mut protected, mut public) = (0, 0);
    for document in documents {
        for (method, path, operation) in operations(&document) {
            let status = call_without_credentials(&method, &path).await;
            let declared = operation["security"]
                .as_array()
                .is_some_and(|requirements| !requirements.is_empty());
            if declared && operation["responses"]["101"].is_object() {
                // A WebSocket upgrade refuses a request that is not one before
                // it looks for credentials, and a router driven in-process
                // cannot be upgraded: what an upgrade does with a caller that
                // has none is beyond this test's reach.
                assert_eq!(status, StatusCode::BAD_REQUEST, "{method} {path}");
            } else if declared {
                protected += 1;
                assert_eq!(status, StatusCode::UNAUTHORIZED, "{method} {path}");
                for answer in ["401", "403"] {
                    assert!(
                        operation["responses"][answer].is_object(),
                        "{method} {path} demands credentials and should document its {answer}"
                    );
                }
            } else {
                public += 1;
                assert_ne!(status, StatusCode::UNAUTHORIZED, "{method} {path}");
                assert_ne!(status, StatusCode::FORBIDDEN, "{method} {path}");
            }
        }
    }
    assert!(
        protected > 0 && public > 0,
        "both kinds should have been seen"
    );
}

#[test]
fn a_protected_operation_keeps_its_own_forbidden_answer_beside_the_middlewares() {
    let document = parsed(&to_json(&for_version(&served_versions()[0])));
    let responses = &document["paths"]["/api/v10/pages/{page_id}"]["get"]["responses"];
    let forbidden = responses["403"]["description"].as_str().expect("a 403");
    assert!(forbidden.contains("No such page"), "{forbidden}");
    assert!(forbidden.contains("lacks the scope"), "{forbidden}");

    let me = &document["paths"]["/api/v10/me"]["get"];
    assert_eq!(
        me["security"],
        json!([{ "bearer": [] }, { "session_cookie": [] }]),
        "either credential, not both"
    );
    let upgrade = &document["paths"]["/api/v10/realtime"]["get"];
    assert_eq!(
        upgrade["security"],
        json!([{ "bearer": [] }, { "realtime_ticket": [] }]),
        "an upgrade takes a ticket where a browser cannot send a header, never the cookie"
    );
}

// ---- True: against the golden fixtures --------------------------------------

/// Each REST fixture in `contracts/fixtures/` and the component schema its
/// message has in the documents. The JSON Schemas in `schemas/` stay the
/// source of truth for the JSON; this holds the OpenAPI schemas, which are
/// derived from the same Rust types, to the same golden payloads.
const FIXTURES: [(&str, &str); 16] = [
    ("health.json", "HealthResponse"),
    ("versions-request.json", "VersionsRequest"),
    ("versions.json", "VersionsResponse"),
    ("version-not-served.json", "VersionNotServed"),
    ("meta.json", "MetaResponse"),
    ("me.json", "MeResponse"),
    ("pages.json", "ListPagesResponse"),
    ("bin.json", "ListPagesResponse"),
    ("page.json", "PageSummary"),
    ("create-page.json", "CreatePageRequest"),
    ("create-page-with-id.json", "CreatePageRequest"),
    ("page-ids.json", "PageIds"),
    ("realtime-ticket.json", "RealtimeTicketResponse"),
    ("telemetry-config.json", "TelemetryConfigResponse"),
    ("drawing-settings.json", "DrawingSettings"),
    ("drawing-settings-update.json", "DrawingSettingsUpdate"),
];

#[test]
fn the_golden_fixtures_fit_the_documents_schemas() {
    // Every schema of every document, by name. A name two documents share is
    // the same Rust type, so the same schema.
    let mut schemas = serde_json::Map::new();
    for document in generated().values() {
        if let Some(found) = parsed(document)["components"]["schemas"].as_object() {
            schemas.extend(found.clone());
        }
    }
    let components = json!({ "schemas": schemas });

    for (fixture, schema) in FIXTURES {
        assert!(
            components["schemas"][schema].is_object(),
            "no document has the schema `{schema}`"
        );
        let path = repo_root().join("contracts/fixtures").join(fixture);
        let instance: Value = serde_json::from_str(
            &fs::read_to_string(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display())),
        )
        .expect("a fixture is JSON");
        let root = json!({
            "$schema": "https://json-schema.org/draft/2020-12/schema",
            "$ref": format!("#/components/schemas/{schema}"),
            "components": components,
        });
        let validator = jsonschema::validator_for(&root)
            .unwrap_or_else(|e| panic!("`{schema}` is not a usable JSON Schema: {e}"));
        let errors: Vec<String> = validator
            .iter_errors(&instance)
            .map(|error| format!("{error} (at {})", error.instance_path()))
            .collect();
        assert!(
            errors.is_empty(),
            "{fixture} does not fit `{schema}`: {errors:#?}"
        );
    }
}

/// The schema is not so loose that anything fits it.
#[test]
fn a_document_schema_refuses_a_payload_of_the_wrong_shape() {
    let document = parsed(&to_json(&for_version(&served_versions()[0])));
    let root = json!({
        "$schema": "https://json-schema.org/draft/2020-12/schema",
        "$ref": "#/components/schemas/PageSummary",
        "components": document["components"],
    });
    let validator = jsonschema::validator_for(&root).expect("a usable schema");

    assert!(!validator.is_valid(&json!({ "id": 7 })));
    assert!(!validator.is_valid(&json!({})));
    let mut page: Value = serde_json::from_str(
        &fs::read_to_string(repo_root().join("contracts/fixtures/page.json")).expect("fixture"),
    )
    .expect("a fixture is JSON");
    assert!(validator.is_valid(&page));
    page["paper"] = json!("graph-paper-nobody-defined");
    assert!(!validator.is_valid(&page), "paper is a closed vocabulary");
}

// ---- Served ----------------------------------------------------------------

#[tokio::test]
async fn the_unversioned_document_is_served_at_its_frozen_address() {
    let (status, content_type, body) = get(UNVERSIONED_PATH).await;

    assert_eq!(status, StatusCode::OK);
    assert_eq!(content_type.as_deref(), Some("application/json"));
    assert_eq!(
        String::from_utf8(body).expect("utf-8"),
        unversioned_document()
    );

    let document = parsed(&unversioned_document());
    for path in [
        HANDSHAKE_PATH,
        "/health",
        "/auth/login",
        "/auth/callback",
        "/auth/logout",
        "/auth/mobile/callback",
        "/.well-known/assetlinks.json",
        UNVERSIONED_PATH,
        "/api/openapi/{document}",
    ] {
        assert!(
            document["paths"][path].is_object(),
            "{path} should be documented"
        );
    }
    // The handshake never rejects, a bodiless one included, so the contract
    // must not tell a generated client that its body is mandatory.
    let handshake_body = &document["paths"][HANDSHAKE_PATH]["post"]["requestBody"];
    assert!(
        handshake_body.is_object(),
        "the handshake documents its body"
    );
    assert_ne!(
        handshake_body["required"], true,
        "the handshake's body is optional"
    );
    assert!(
        operations(&document)
            .iter()
            .all(|(_, path, _)| protocol::versioning::route_version(path).is_none()),
        "no version's operation belongs in the unversioned document"
    );
}

#[tokio::test]
async fn each_served_version_has_its_own_document() {
    for (version, expected) in version_documents() {
        let uri = format!("{VERSION_DOCUMENTS_ROOT}{}.json", version.name);
        let (status, content_type, body) = get(&uri).await;

        assert_eq!(status, StatusCode::OK, "{uri}");
        assert_eq!(content_type.as_deref(), Some("application/json"));
        let served: Value = serde_json::from_slice(&body).expect("a document is JSON");
        assert_eq!(served, expected, "{uri}");

        let root = version_root(version.name);
        for operation in ["/meta", "/pages", "/pages/{page_id}", "/realtime-ticket"] {
            assert!(
                served["paths"][format!("{root}{operation}")].is_object(),
                "{uri} should document {root}{operation}"
            );
        }
    }
}

#[tokio::test]
async fn a_deprecated_versions_document_says_so() {
    let (_, _, body) = get("/api/openapi/v9000.json").await;
    let deprecated: Value = serde_json::from_slice(&body).expect("a document is JSON");
    let description = deprecated["info"]["description"]
        .as_str()
        .expect("description");
    assert!(description.contains("**Deprecated.**"), "{description}");
    assert!(
        description.contains("2031-01-01T00:00:00Z"),
        "{description}"
    );

    let (_, _, body) = get("/api/openapi/v10.json").await;
    let current: Value = serde_json::from_slice(&body).expect("a document is JSON");
    let description = current["info"]["description"]
        .as_str()
        .expect("description");
    assert!(!description.contains("Deprecated"), "{description}");
}

/// A retired version's document answers as its routes do, so its address is
/// never mistaken for a mistyped one.
#[tokio::test]
async fn an_unserved_versions_document_is_the_version_not_served_error() {
    for uri in ["/api/openapi/v8.json", "/api/openapi/v77.json"] {
        let (status, _, body) = get(uri).await;
        assert!(
            VersionNotServed::matches(status.as_u16(), &body),
            "{uri} answered {status}"
        );
    }
    let (_, _, body) = get("/api/openapi/v8.json").await;
    let error: VersionNotServed = serde_json::from_slice(&body).expect("the error body");
    assert_eq!(error.version, "v8");
}

#[tokio::test]
async fn a_name_that_is_no_version_has_no_document() {
    for uri in [
        "/api/openapi/v10",
        "/api/openapi/v10.yaml",
        "/api/openapi/unversioned.json",
        "/api/openapi/..%2Fv9.json",
        "/api/openapi/V10.json",
        "/api/openapi/v09.json",
    ] {
        let (status, _, body) = get(uri).await;
        assert_eq!(status, StatusCode::NOT_FOUND, "{uri}");
        assert!(!VersionNotServed::matches(status.as_u16(), &body), "{uri}");
    }
}

#[test]
fn the_document_routes_are_recognised_as_such() {
    assert!(super::is_document_route(UNVERSIONED_PATH));
    assert!(super::is_document_route("/api/openapi/v10.json"));
    assert!(super::is_document_route("/api/openapi/anything"));
    assert!(!super::is_document_route("/api/openapi"));
    assert!(!super::is_document_route("/api/pages"));
    assert!(!super::is_document_route("/api/v10/openapi.json"));
    assert!(!super::is_document_route(HANDSHAKE_PATH));
}
