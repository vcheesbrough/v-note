//! The user's drawing settings (#260), end to end through a real server, real
//! library sockets and a real Postgres: the settings are the user's, not a
//! device's — every device reads the same ones, a change on one reaches the
//! others while they are open, and an older update never comes back.
//!
//! Compiled only with the `postgres-tests` feature; `scripts/rust-ci-test.sh`
//! provides `DATABASE_URL`, and `#[sqlx::test]` gives each test a fresh
//! migrated database.

#![cfg(feature = "postgres-tests")]

mod common;

use std::sync::Arc;
use std::time::Duration;

use axum::body::{Body, to_bytes};
use axum::http::{Method, Request, StatusCode, header};
use futures_util::StreamExt;
use protocol::{
    CreatePageRequest, DrawingSettings, DrawingSettingsUpdate, LibraryEvent, PEN_TOOL_ID, Paper,
    ToolPreset,
};
use server::build_router;
use sqlx::PgPool;
use tokio::net::TcpStream;
use tower::util::ServiceExt;
use yawc::frame::OpCode;
use yawc::{HttpRequest, Options, WebSocket};

use common::{SignedTokenClaims, sign_test_token, test_auth_config, test_jwks_cache};

const OWNER: &str = "settings-owner";
const STRANGER: &str = "settings-stranger";
const SETTINGS: &str = "/api/v10/settings/drawing";

/// Two installations of the app, as the same user.
const PHONE: &str = "client-phone-0001";
const TABLET: &str = "client-tablet-0001";

type Socket = WebSocket<TcpStream>;

fn token(user: &str) -> String {
    sign_test_token(SignedTokenClaims::valid_for(&test_auth_config(), user))
}

/// One server under test: REST calls go through `app`, sockets dial `address`,
/// and both share one state — so a REST update reaches the open sockets' hub.
struct Server {
    app: axum::Router,
    address: std::net::SocketAddr,
}

async fn serve(pool: &PgPool) -> Server {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("binds");
    let address = listener.local_addr().expect("has an address");
    let app = build_router(
        "test-version".to_string(),
        Arc::new(test_auth_config()),
        Arc::new(test_jwks_cache()),
        pool.clone(),
    );
    let served = app.clone();
    tokio::spawn(async move { axum::serve(listener, served).await.expect("serves") });
    Server { app, address }
}

/// One REST call as `user`: the status and the body.
async fn call(
    server: &Server,
    user: &str,
    method: Method,
    uri: &str,
    json: Option<String>,
) -> (StatusCode, Vec<u8>) {
    let mut request = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::AUTHORIZATION, format!("Bearer {}", token(user)));
    let body = match json {
        Some(json) => {
            request = request.header(header::CONTENT_TYPE, "application/json");
            Body::from(json)
        }
        None => Body::empty(),
    };
    let response = server
        .app
        .clone()
        .oneshot(request.body(body).expect("request builds"))
        .await
        .expect("request succeeds");
    let status = response.status();
    let bytes = to_bytes(response.into_body(), usize::MAX)
        .await
        .expect("body reads");
    (status, bytes.to_vec())
}

async fn settings_of(server: &Server, user: &str) -> DrawingSettings {
    let (status, body) = call(server, user, Method::GET, SETTINGS, None).await;
    assert_eq!(status, StatusCode::OK);
    serde_json::from_slice(&body).expect("drawing settings")
}

fn pen(color: &str, width: f64) -> ToolPreset {
    let mut pen = ToolPreset::default_pen();
    pen.style.parameters.color = color.to_string();
    pen.style.parameters.width = width;
    pen
}

fn pen_update(client: &str, seq: u64, color: &str) -> DrawingSettingsUpdate {
    DrawingSettingsUpdate {
        client_id: client.to_string(),
        client_seq: seq,
        tools: vec![pen(color, 6.5)],
        new_page_paper: None,
    }
}

fn paper_update(client: &str, seq: u64, paper: Paper) -> DrawingSettingsUpdate {
    DrawingSettingsUpdate {
        client_id: client.to_string(),
        client_seq: seq,
        tools: Vec::new(),
        new_page_paper: Some(paper),
    }
}

async fn patch(server: &Server, user: &str, body: String) -> (StatusCode, Vec<u8>) {
    call(server, user, Method::PATCH, SETTINGS, Some(body)).await
}

/// Sends `update` as `OWNER` and returns the settings it is answered with.
async fn apply(server: &Server, update: &DrawingSettingsUpdate) -> DrawingSettings {
    let body = serde_json::to_string(update).expect("serializes");
    let (status, body) = patch(server, OWNER, body).await;
    assert_eq!(status, StatusCode::OK, "{}", String::from_utf8_lossy(&body));
    serde_json::from_slice(&body).expect("drawing settings")
}

fn pen_color(settings: &DrawingSettings) -> &str {
    &settings
        .tool_style(PEN_TOOL_ID)
        .expect("the pen is always answered")
        .parameters
        .color
}

/// Opens the library channel as a Bearer caller (Android's path), subscribed
/// to the drawing settings or not.
async fn open_library(server: &Server, user: &str, query: &str) -> Socket {
    let stream = TcpStream::connect(server.address).await.expect("connects");
    let url = format!("ws://{}/api/v10/realtime{query}", server.address)
        .parse()
        .expect("url");
    WebSocket::handshake_with_request(
        url,
        stream,
        Options::default(),
        HttpRequest::builder().header("Authorization", format!("Bearer {}", token(user))),
    )
    .await
    .expect("upgrades")
}

/// The next library event, skipping control frames.
async fn next_event(socket: &mut Socket) -> LibraryEvent {
    loop {
        let frame = tokio::time::timeout(Duration::from_secs(30), socket.next())
            .await
            .expect("the server sends within 30s")
            .expect("the socket stays open");
        match frame.opcode() {
            OpCode::Text => {
                return serde_json::from_slice(frame.payload()).expect("a library event");
            }
            OpCode::Close => panic!("the server closed the socket"),
            _ => {}
        }
    }
}

/// Creates a page as `user`: a library event every one of the user's library
/// sockets is sent, whatever else it asked for — the marker a test reads up to
/// when it asserts that something was *not* sent before it.
async fn create_page(server: &Server, user: &str) -> String {
    let body = serde_json::to_string(&CreatePageRequest {
        id: None,
        title: None,
        paper: Paper::None,
    })
    .expect("serializes");
    let (status, body) = call(server, user, Method::POST, "/api/v10/pages", Some(body)).await;
    assert_eq!(status, StatusCode::CREATED);
    let page: protocol::PageResponse = serde_json::from_slice(&body).expect("a page");
    page.page.id
}

async fn row_count(pool: &PgPool, query: &'static str) -> i64 {
    sqlx::query_scalar(query)
        .fetch_one(pool)
        .await
        .expect("counts")
}

async fn metrics_text() -> String {
    let response = server::observability::metrics_handler().await;
    String::from_utf8(
        to_bytes(response.into_body(), usize::MAX)
            .await
            .expect("metrics body")
            .to_vec(),
    )
    .expect("utf-8")
}

/// The value of `sovereign_notes_settings_updates_total{result="…"}`; 0 before its
/// first increment.
async fn updates_counted(result: &str) -> u64 {
    let series = format!("sovereign_notes_settings_updates_total{{result=\"{result}\"}} ");
    metrics_text()
        .await
        .lines()
        .find_map(|line| line.strip_prefix(&series))
        .map_or(0, |value| value.trim().parse().expect("a count"))
}

#[sqlx::test(migrations = "./migrations")]
async fn a_new_user_starts_from_the_defaults_with_nothing_stored(pool: PgPool) {
    let server = serve(&pool).await;

    let settings = settings_of(&server, OWNER).await;

    assert_eq!(settings, DrawingSettings::default());
    assert_eq!(settings.revision, 0);
    assert_eq!(
        row_count(&pool, "SELECT COUNT(*) FROM user_settings").await,
        0,
        "reading creates nothing"
    );
}

#[sqlx::test(migrations = "./migrations")]
async fn the_settings_need_credentials(pool: PgPool) {
    let server = serve(&pool).await;
    for method in [Method::GET, Method::PATCH] {
        let response = server
            .app
            .clone()
            .oneshot(
                Request::builder()
                    .method(method.clone())
                    .uri(SETTINGS)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from("{}"))
                    .expect("request builds"),
            )
            .await
            .expect("request succeeds");
        assert_eq!(response.status(), StatusCode::UNAUTHORIZED, "{method}");
    }
}

/// What "signing in on a new device" and "after clearing app data" are to the
/// server: a client that holds nothing reads the settings, and gets the ones
/// the user's other devices made — not the defaults.
#[sqlx::test(migrations = "./migrations")]
async fn a_device_that_holds_nothing_reads_what_the_users_other_devices_set(pool: PgPool) {
    let server = serve(&pool).await;

    let first = apply(&server, &pen_update(PHONE, 1, "#1E3A8A")).await;
    assert_eq!(first.revision, 1);
    let second = apply(&server, &paper_update(TABLET, 1, Paper::RuledWide)).await;
    assert_eq!(second.revision, 2);

    let read = settings_of(&server, OWNER).await;
    assert_eq!(read, second);
    assert_eq!(pen_color(&read), "#1E3A8A");
    assert_eq!(
        read.tool_style(PEN_TOOL_ID)
            .expect("the pen")
            .parameters
            .width,
        6.5
    );
    assert_eq!(read.new_page_paper, Paper::RuledWide);

    // They are that user's alone.
    assert_eq!(
        settings_of(&server, STRANGER).await,
        DrawingSettings::default()
    );
}

/// An update changes what it names and nothing else, so two devices changing
/// different settings never undo each other.
#[sqlx::test(migrations = "./migrations")]
async fn an_update_leaves_the_settings_it_does_not_name(pool: PgPool) {
    let server = serve(&pool).await;
    apply(&server, &pen_update(PHONE, 1, "#B91C1C")).await;
    apply(&server, &paper_update(TABLET, 1, Paper::SquaredSmall)).await;

    let after_pen = apply(&server, &pen_update(TABLET, 2, "#1E3A8A")).await;
    assert_eq!(after_pen.new_page_paper, Paper::SquaredSmall);
    let after_paper = apply(&server, &paper_update(PHONE, 2, Paper::RuledNarrow)).await;
    assert_eq!(pen_color(&after_paper), "#1E3A8A");
    assert_eq!(after_paper.new_page_paper, Paper::RuledNarrow);
    assert_eq!(after_paper.revision, 4);
}

/// Newest arrival wins between devices…
#[sqlx::test(migrations = "./migrations")]
async fn the_newest_arrival_wins(pool: PgPool) {
    let server = serve(&pool).await;
    apply(&server, &pen_update(PHONE, 1, "#B91C1C")).await;
    let latest = apply(&server, &pen_update(TABLET, 1, "#1E3A8A")).await;

    assert_eq!(pen_color(&latest), "#1E3A8A");
    assert_eq!(settings_of(&server, OWNER).await, latest);
}

/// …and a retried update never puts an older value back. The phone's answer
/// was lost, the tablet changed the pen meanwhile, and the phone retries: it
/// is told the settings as they stand, and nothing changes.
#[sqlx::test(migrations = "./migrations")]
async fn a_retried_update_does_not_put_its_older_value_back(pool: PgPool) {
    let server = serve(&pool).await;
    let stale_before = updates_counted("stale").await;
    let phone = pen_update(PHONE, 1, "#B91C1C");
    apply(&server, &phone).await;
    let latest = apply(&server, &pen_update(TABLET, 1, "#1E3A8A")).await;

    let retried = apply(&server, &phone).await;

    assert_eq!(retried, latest, "answered with the settings as they stand");
    assert_eq!(pen_color(&retried), "#1E3A8A");
    assert_eq!(retried.revision, 2, "a stale update is not a revision");
    assert_eq!(settings_of(&server, OWNER).await, latest);
    assert!(updates_counted("stale").await > stale_before);
}

/// A `client_id` is the caller's to choose, and a device mints a new one on
/// every reinstall: the counters kept per user are bounded, and the
/// installations least recently applied for are the ones forgotten.
#[sqlx::test(migrations = "./migrations")]
async fn the_installations_remembered_per_user_are_bounded(pool: PgPool) {
    const KEPT: i64 = 32;
    let server = serve(&pool).await;
    apply(&server, &pen_update(PHONE, 1, "#B91C1C")).await;
    apply(&server, &pen_update(TABLET, 1, "#1E3A8A")).await;
    // The phone is seen again, so the tablet is now the least recent.
    apply(&server, &pen_update(PHONE, 2, "#B91C1C")).await;

    for install in 0..KEPT - 1 {
        apply(
            &server,
            &pen_update(&format!("reinstall-{install:04}"), 1, "#006400"),
        )
        .await;
    }

    assert_eq!(
        row_count(&pool, "SELECT count(*) FROM user_settings_clients").await,
        KEPT
    );
    assert_eq!(
        row_count(
            &pool,
            "SELECT count(*) FROM user_settings_clients WHERE client_id = 'client-tablet-0001'"
        )
        .await,
        0,
        "the least recently seen installation is the one forgotten"
    );
    // The phone was kept, so its counter still stands: a replay is dropped.
    let before = settings_of(&server, OWNER).await;
    assert_eq!(
        apply(&server, &pen_update(PHONE, 2, "#1E3A8A")).await,
        before
    );
}

/// An update overtaken on the way — the same device's later change arrived
/// first — is dropped when it finally lands.
#[sqlx::test(migrations = "./migrations")]
async fn an_update_that_arrives_after_a_later_one_from_its_device_is_not_applied(pool: PgPool) {
    let server = serve(&pool).await;
    apply(&server, &pen_update(PHONE, 1, "#B91C1C")).await;
    let later = apply(&server, &paper_update(PHONE, 3, Paper::RuledWide)).await;

    let delayed = apply(&server, &paper_update(PHONE, 2, Paper::SquaredLarge)).await;

    assert_eq!(delayed, later);
    assert_eq!(delayed.new_page_paper, Paper::RuledWide);
    // Another device's counter is its own: the same number from the tablet
    // is a new update.
    let tablet = apply(&server, &paper_update(TABLET, 2, Paper::SquaredLarge)).await;
    assert_eq!(tablet.new_page_paper, Paper::SquaredLarge);
    assert_eq!(tablet.revision, later.revision + 1);
}

/// Updates racing each other are applied one at a time: none is lost, and
/// each is answered with a revision of its own.
#[sqlx::test(migrations = "./migrations")]
async fn concurrent_updates_each_take_a_revision(pool: PgPool) {
    let server = Arc::new(serve(&pool).await);
    let mut tasks = Vec::new();
    for device in 0..8 {
        let server = Arc::clone(&server);
        tasks.push(tokio::spawn(async move {
            let client = format!("client-racing-{device:04}");
            apply(&server, &paper_update(&client, 1, Paper::RuledWide))
                .await
                .revision
        }));
    }
    let mut revisions = Vec::new();
    for task in tasks {
        revisions.push(task.await.expect("the update completes"));
    }
    revisions.sort_unstable();

    assert_eq!(revisions, (1..=8).collect::<Vec<u64>>());
    assert_eq!(settings_of(&server, OWNER).await.revision, 8);
}

/// Every kind of invalid value is refused with `422` and nothing is stored:
/// the settings stay what they were, which is what the device goes back to.
#[sqlx::test(migrations = "./migrations")]
async fn an_invalid_update_is_refused_and_the_settings_stay_as_they_were(pool: PgPool) {
    let server = serve(&pool).await;
    let before = apply(&server, &pen_update(PHONE, 1, "#1E3A8A")).await;
    let invalid_before = updates_counted("invalid").await;

    let valid = serde_json::to_value(pen_update(PHONE, 2, "#B91C1C")).expect("serializes");
    let with = |pointer: &str, value: serde_json::Value| {
        let mut body = valid.clone();
        *body.pointer_mut(pointer).expect("the pointer exists") = value;
        body
    };
    let mut no_change = valid.clone();
    no_change
        .as_object_mut()
        .expect("an object")
        .remove("tools");
    let mut unknown_paper = no_change.clone();
    unknown_paper["new_page_paper"] = "graph-paper-nobody-defined".into();
    let cases = [
        (
            "a lowercase colour",
            with("/tools/0/style/parameters/color", "#b91c1c".into()),
        ),
        (
            "a colour that is not one",
            with("/tools/0/style/parameters/color", "red".into()),
        ),
        (
            "a width off the half-step grid",
            with("/tools/0/style/parameters/width", 4.25.into()),
        ),
        (
            "a width out of range",
            with("/tools/0/style/parameters/width", 64.0.into()),
        ),
        (
            "a retired style version",
            with("/tools/0/style/style_version", 1.into()),
        ),
        (
            "an unknown tool kind",
            with("/tools/0/style/tool_kind", "airbrush".into()),
        ),
        ("an unknown tool", with("/tools/0/id", "highlighter".into())),
        ("a malformed client id", with("/client_id", "no".into())),
        ("a client seq of zero", with("/client_seq", 0.into())),
        ("nothing to change", no_change),
        ("an unknown paper", unknown_paper),
    ];
    for (what, body) in &cases {
        let (status, _) = patch(&server, OWNER, body.to_string()).await;
        assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY, "{what}");
    }

    assert_eq!(settings_of(&server, OWNER).await, before);
    // The refused updates did not use up the client's counter either: the
    // same `client_seq` with a valid value is applied.
    let applied = apply(&server, &pen_update(PHONE, 2, "#B91C1C")).await;
    assert_eq!(pen_color(&applied), "#B91C1C");
    // Ten of the cases are refused by the handler and counted; the unknown
    // paper never parses, so the extractor refuses it first.
    assert!(updates_counted("invalid").await >= invalid_before + 10);
}

/// A change made on one device reaches the user's other devices while they
/// are open: every library socket that subscribed is sent the whole settings.
/// One that did not subscribe — the SPA's — is sent nothing, and neither is
/// another user's.
#[sqlx::test(migrations = "./migrations")]
async fn a_change_reaches_the_users_open_devices_that_subscribed_and_nobody_else(pool: PgPool) {
    let server = serve(&pool).await;
    let mut tablet = open_library(&server, OWNER, "?drawing_settings=true").await;
    let mut spa = open_library(&server, OWNER, "").await;
    let mut declined = open_library(&server, OWNER, "?drawing_settings=false").await;
    let mut stranger = open_library(&server, STRANGER, "?drawing_settings=true").await;

    let pen = apply(&server, &pen_update(PHONE, 1, "#1E3A8A")).await;
    let paper = apply(&server, &paper_update(PHONE, 2, Paper::RuledWide)).await;

    for expected in [&pen, &paper] {
        match next_event(&mut tablet).await {
            LibraryEvent::DrawingSettingsChanged { settings } => assert_eq!(&settings, expected),
            other => panic!("expected the settings, got {other:?}"),
        }
    }
    assert_eq!(paper.new_page_paper, Paper::RuledWide);
    assert_eq!(pen_color(&paper), "#1E3A8A");

    // Each of the others is sent its owner's next page event and nothing
    // before it: the settings never went to it.
    let owners_page = create_page(&server, OWNER).await;
    for socket in [&mut spa, &mut declined] {
        match next_event(socket).await {
            LibraryEvent::PageCreated { page } => assert_eq!(page.id, owners_page),
            other => panic!("only the page event is sent, got {other:?}"),
        }
    }
    let strangers_page = create_page(&server, STRANGER).await;
    match next_event(&mut stranger).await {
        LibraryEvent::PageCreated { page } => assert_eq!(page.id, strangers_page),
        other => panic!("another user's settings are never sent, got {other:?}"),
    }
}

/// An update that was not applied changed nothing, so nothing is announced.
#[sqlx::test(migrations = "./migrations")]
async fn a_stale_update_is_not_announced(pool: PgPool) {
    let server = serve(&pool).await;
    let update = pen_update(PHONE, 1, "#1E3A8A");
    apply(&server, &update).await;
    let mut tablet = open_library(&server, OWNER, "?drawing_settings=true").await;

    apply(&server, &update).await;

    let page = create_page(&server, OWNER).await;
    match next_event(&mut tablet).await {
        LibraryEvent::PageCreated { page: created } => assert_eq!(created.id, page),
        other => panic!("a stale update is not an event, got {other:?}"),
    }
}

/// `drawing_settings` is `true` or `false`; anything else is a malformed
/// request, not a silent "no".
#[sqlx::test(migrations = "./migrations")]
async fn a_malformed_subscription_is_a_bad_request(pool: PgPool) {
    let server = serve(&pool).await;
    let response = server
        .app
        .clone()
        .oneshot(
            Request::builder()
                .uri("/api/v10/realtime?drawing_settings=maybe")
                .header(header::AUTHORIZATION, format!("Bearer {}", token(OWNER)))
                .body(Body::empty())
                .expect("request builds"),
        )
        .await
        .expect("request succeeds");
    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

/// The stored shape is the one the settings grow into (#260 AC8): the tools
/// are a collection keyed by tool id, beside the user's scalar preferences.
#[sqlx::test(migrations = "./migrations")]
async fn the_tools_are_stored_as_a_collection_beside_the_preferences(pool: PgPool) {
    let server = serve(&pool).await;
    apply(&server, &pen_update(PHONE, 1, "#1E3A8A")).await;
    apply(&server, &paper_update(PHONE, 2, Paper::RuledWide)).await;

    let (tool_id, color): (String, String) = sqlx::query_as(
        "SELECT tool_id, style #>> '{parameters,color}' FROM user_tool_presets WHERE owner_id = $1",
    )
    .bind(OWNER)
    .fetch_one(&pool)
    .await
    .expect("one tool row");
    assert_eq!((tool_id.as_str(), color.as_str()), (PEN_TOOL_ID, "#1E3A8A"));

    // A second tool is a second row: nothing about the pen's is replaced.
    sqlx::query(
        "INSERT INTO user_tool_presets (owner_id, tool_id, style)
         SELECT owner_id, 'highlighter', style FROM user_tool_presets WHERE owner_id = $1",
    )
    .bind(OWNER)
    .execute(&pool)
    .await
    .expect("a second tool fits beside the first");
    // This version answers the tools it knows, and is not broken by one it
    // does not.
    let read = settings_of(&server, OWNER).await;
    assert_eq!(read.tools.len(), 1);
    assert_eq!(pen_color(&read), "#1E3A8A");
    assert_eq!(read.new_page_paper, Paper::RuledWide);
}
