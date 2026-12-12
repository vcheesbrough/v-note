//! The one-off import of the pre-rename database (#658), against a real
//! Postgres: `migrate` copies a legacy database into a new, empty one, verifies
//! row counts, and never writes to the legacy side.
//!
//! Compiled only with the `postgres-tests` feature; `scripts/rust-ci-test.sh`
//! provides `DATABASE_URL`. `#[sqlx::test]` hands each test an empty database
//! (the destination); the legacy database is created next to it.

#![cfg(feature = "postgres-tests")]

use std::collections::BTreeMap;

use server::migrate::{ImportOutcome, MARKER_TABLE, import_legacy, migrator};
use sqlx::migrate::{Migration, Migrator};
use sqlx::postgres::{PgConnectOptions, PgPoolOptions};
use sqlx::{AssertSqlSafe, Connection, PgConnection};

/// The newest embedded migration: a legacy database "one release behind"
/// lacks exactly this one.
fn newest_version() -> i64 {
    migrator()
        .iter()
        .map(|migration| migration.version)
        .max()
        .expect("the server embeds migrations")
}

fn all_but_newest() -> Migrator {
    let newest = newest_version();
    let older: Vec<Migration> = migrator()
        .iter()
        .filter(|migration| migration.version != newest)
        .cloned()
        .collect();
    Migrator::with_migrations(older)
}

/// A second database on the same server, standing in for the old one.
async fn legacy_database(destination: &PgConnectOptions, schema: &Migrator) -> PgConnectOptions {
    let name = format!("legacy_{}", uuid::Uuid::new_v4().simple());
    let mut admin = PgConnection::connect_with(destination)
        .await
        .expect("connect to create the legacy database");
    sqlx::query(AssertSqlSafe(format!("CREATE DATABASE {name}")))
        .execute(&mut admin)
        .await
        .expect("create the legacy database");
    let options = destination.clone().database(&name);
    let mut legacy = PgConnection::connect_with(&options)
        .await
        .expect("connect to the legacy database");
    schema.run(&mut legacy).await.expect("legacy schema");
    options
}

async fn seed(options: &PgConnectOptions) {
    let mut connection = PgConnection::connect_with(options).await.expect("connect");
    sqlx::query(
        "INSERT INTO pages (id, owner_id, title, created_at, updated_at) VALUES
           ('page_a', 'owner-1', 'First', '2026-06-10T22:00:00Z', '2026-06-11T08:30:00.123456Z'),
           ('page_b', 'owner-2', 'Ünïcode \"quoted\"', '2026-07-01T00:00:00Z', '2026-07-01T00:00:00Z')",
    )
    .execute(&mut connection)
    .await
    .expect("seed pages");
    // Children of `pages`: these only load if their parent rows arrive first.
    sqlx::query(
        "INSERT INTO stroke_batches (page_id, seq, client_batch_id, strokes, revision) VALUES
           ('page_a', 1, 'batch-1', '[{\"id\":\"s1\",\"points\":[[0.5,1.25,0.75]]}]', 1),
           ('page_a', 2, 'batch-2', '[]', 2),
           ('page_b', 1, 'batch-3', '[{\"id\":\"s2\",\"points\":[]}]', 1)",
    )
    .execute(&mut connection)
    .await
    .expect("seed stroke batches");
}

/// Every row of `table` as JSON text, in a stable order.
async fn rows(options: &PgConnectOptions, table: &str) -> Vec<String> {
    let mut connection = PgConnection::connect_with(options).await.expect("connect");
    sqlx::query_scalar(AssertSqlSafe(format!(
        "SELECT row_to_json(t)::text FROM {table} AS t ORDER BY 1"
    )))
    .fetch_all(&mut connection)
    .await
    .expect("read rows")
}

async fn applied(options: &PgConnectOptions) -> Vec<i64> {
    let mut connection = PgConnection::connect_with(options).await.expect("connect");
    sqlx::query_scalar("SELECT version FROM _sqlx_migrations ORDER BY version")
        .fetch_all(&mut connection)
        .await
        .expect("read applied migrations")
}

async fn table_exists(options: &PgConnectOptions, table: &str) -> bool {
    let mut connection = PgConnection::connect_with(options).await.expect("connect");
    sqlx::query_scalar("SELECT to_regclass($1) IS NOT NULL")
        .bind(format!("public.{table}"))
        .fetch_one(&mut connection)
        .await
        .expect("look for table")
}

#[sqlx::test(migrations = false)]
async fn an_older_legacy_database_is_copied_whole_and_then_migrated_forward(
    _pool: PgPoolOptions,
    destination: PgConnectOptions,
) {
    let legacy = legacy_database(&destination, &all_but_newest()).await;
    seed(&legacy).await;
    let legacy_pages = rows(&legacy, "pages").await;
    let legacy_batches = rows(&legacy, "stroke_batches").await;

    let mut connection = PgConnection::connect_with(&destination)
        .await
        .expect("connect to the destination");
    let outcome = import_legacy(&mut connection, &legacy, &migrator())
        .await
        .expect("the import succeeds");

    let ImportOutcome::Imported(counts) = outcome else {
        panic!("a first run imports, got {outcome:?}");
    };
    assert_eq!(counts.get("pages"), Some(&2));
    assert_eq!(counts.get("stroke_batches"), Some(&3));
    assert!(
        !counts.contains_key("_sqlx_migrations"),
        "sqlx's bookkeeping is the destination's own, never copied"
    );

    // Identical rows, not merely as many.
    assert_eq!(rows(&destination, "pages").await, legacy_pages);
    assert_eq!(rows(&destination, "stroke_batches").await, legacy_batches);

    // The destination stopped where the legacy database was, so the copy was
    // table-for-table; the newest migration then lands on top of the data.
    assert_eq!(applied(&destination).await, applied(&legacy).await);
    migrator()
        .run(&mut connection)
        .await
        .expect("the schema step applies the rest");
    assert!(applied(&destination).await.contains(&newest_version()));
    assert_eq!(rows(&destination, "pages").await, legacy_pages);

    // The recorded counts are what an operator compares.
    let recorded: sqlx::types::Json<BTreeMap<String, i64>> = sqlx::query_scalar(AssertSqlSafe(
        format!("SELECT row_counts FROM {MARKER_TABLE}"),
    ))
    .fetch_one(&mut connection)
    .await
    .expect("the marker row");
    assert_eq!(recorded.0, counts);

    // The rollback target is untouched: same rows, same migrations, no marker.
    assert_eq!(rows(&legacy, "pages").await, legacy_pages);
    assert_eq!(rows(&legacy, "stroke_batches").await, legacy_batches);
    assert!(!applied(&legacy).await.contains(&newest_version()));
    assert!(!table_exists(&legacy, MARKER_TABLE).await);
}

#[sqlx::test(migrations = false)]
async fn a_second_run_does_not_contact_the_legacy_database(
    _pool: PgPoolOptions,
    destination: PgConnectOptions,
) {
    let legacy = legacy_database(&destination, &migrator()).await;
    seed(&legacy).await;
    let mut connection = PgConnection::connect_with(&destination)
        .await
        .expect("connect to the destination");
    import_legacy(&mut connection, &legacy, &migrator())
        .await
        .expect("the first import succeeds");

    // A legacy database that no longer exists: a run that reached for it fails.
    let gone = destination.clone().database("legacy_database_that_is_gone");
    let outcome = import_legacy(&mut connection, &gone, &migrator())
        .await
        .expect("an imported destination needs no legacy database");

    assert_eq!(outcome, ImportOutcome::AlreadyImported);
    assert_eq!(rows(&destination, "pages").await.len(), 2);
}

#[sqlx::test(migrations = false)]
async fn rows_already_in_the_destination_are_never_copied_over(
    _pool: PgPoolOptions,
    destination: PgConnectOptions,
) {
    let legacy = legacy_database(&destination, &migrator()).await;
    seed(&legacy).await;
    let mut connection = PgConnection::connect_with(&destination)
        .await
        .expect("connect to the destination");
    migrator().run(&mut connection).await.expect("schema");
    sqlx::query("INSERT INTO pages (id, owner_id, title) VALUES ('page_new', 'owner-9', 'New')")
        .execute(&mut connection)
        .await
        .expect("a row written under the new name");

    let error = import_legacy(&mut connection, &legacy, &migrator())
        .await
        .expect_err("existing rows are not overwritten");

    assert!(
        error.to_string().contains("`pages` already holds rows"),
        "{error}"
    );
    // Rolled back whole: only the row that was there, and no marker, so the
    // next run refuses again rather than calling it imported.
    assert_eq!(rows(&destination, "pages").await.len(), 1);
    assert!(rows(&destination, "stroke_batches").await.is_empty());
    assert!(rows(&destination, MARKER_TABLE).await.is_empty());
}

#[sqlx::test(migrations = false)]
async fn a_destination_ahead_of_the_legacy_database_is_refused(
    _pool: PgPoolOptions,
    destination: PgConnectOptions,
) {
    let legacy = legacy_database(&destination, &all_but_newest()).await;
    seed(&legacy).await;
    let mut connection = PgConnection::connect_with(&destination)
        .await
        .expect("connect to the destination");
    migrator().run(&mut connection).await.expect("schema");

    let error = import_legacy(&mut connection, &legacy, &migrator())
        .await
        .expect_err("the schemas cannot be made identical");

    assert!(
        error.to_string().contains(&newest_version().to_string()),
        "{error}"
    );
    assert!(rows(&destination, "pages").await.is_empty());
}

#[sqlx::test(migrations = false)]
async fn a_legacy_migration_this_build_does_not_embed_is_refused(
    _pool: PgPoolOptions,
    destination: PgConnectOptions,
) {
    let legacy = legacy_database(&destination, &migrator()).await;
    let mut legacy_connection = PgConnection::connect_with(&legacy).await.expect("connect");
    sqlx::query(
        "INSERT INTO _sqlx_migrations (version, description, success, checksum, execution_time)
         VALUES (29990101000000, 'from a newer release', TRUE, '\\x00', 0)",
    )
    .execute(&mut legacy_connection)
    .await
    .expect("record an unknown migration");
    let mut connection = PgConnection::connect_with(&destination)
        .await
        .expect("connect to the destination");

    let error = import_legacy(&mut connection, &legacy, &migrator())
        .await
        .expect_err("an unknown schema cannot be reproduced");

    assert!(error.to_string().contains("29990101000000"), "{error}");
    assert!(
        !table_exists(&destination, "pages").await,
        "nothing is applied before the legacy versions are known to be reproducible"
    );
}
