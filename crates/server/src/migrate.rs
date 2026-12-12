//! `sovereign-notes-server migrate`: the one-shot step a deploy runs before the
//! server is replaced (#658, the cross-repo `migrations` contract).
//!
//! Two steps, in this order:
//!
//! 1. **Legacy import** — only when `legacy-database.host` is set. The product
//!    was renamed, and with it the database, its owning role and the Docker
//!    volume. A volume cannot be renamed, so the new database lives in a new
//!    volume behind a new Postgres, and this step copies the old database into
//!    it once. The old database is only ever read (one `REPEATABLE READ READ
//!    ONLY` transaction), so it stays intact as the rollback target.
//! 2. **Schema** — every embedded migration not yet applied.
//!
//! The copy is logical, over two ordinary connections (`COPY … TO STDOUT` piped
//! into `COPY … FROM STDIN`), so it needs no `pg_dump` in the image and no
//! second image. To make a table-for-table copy valid the new database is first
//! migrated to *exactly* the versions the old one has applied, the rows are
//! copied, and only then does the schema step apply anything newer on top of
//! the real data, as it would have on the old database.
//!
//! Idempotent: a successful import commits a row in [`MARKER_TABLE`] in the
//! same transaction as the data, and a run that finds it does not connect to
//! the old database at all. An import that fails part-way rolls back and
//! leaves nothing behind but the (empty) schema.

use std::collections::{BTreeMap, BTreeSet};
use std::fmt;

use futures_util::TryStreamExt;
use sqlx::migrate::{Migration, Migrator};
use sqlx::postgres::PgConnectOptions;
use sqlx::{AssertSqlSafe, Connection, PgConnection, Row};
use tracing::Instrument;

use crate::config::{DatabaseConfig, LegacyDatabase};

/// Holds the single row that says the legacy import ran. Created by this step,
/// not by a schema migration: it has to exist before the first one is applied.
pub const MARKER_TABLE: &str = "legacy_import";

/// sqlx's own bookkeeping table. Never copied: the new database records the
/// migrations *it* ran, whose checksums are this build's.
const SQLX_MIGRATIONS_TABLE: &str = "_sqlx_migrations";

/// The embedded schema migrations, shared with the server's startup.
pub fn migrator() -> Migrator {
    sqlx::migrate!("./migrations")
}

pub enum MigrateError {
    /// The legacy password file could not be read. Names the path, never the value.
    PasswordFile {
        path: std::path::PathBuf,
        source: std::io::Error,
    },
    Connect {
        database: &'static str,
        source: sqlx::Error,
    },
    Query {
        context: &'static str,
        source: sqlx::Error,
    },
    Schema(sqlx::migrate::MigrateError),
    /// The old database has a migration this build does not embed, so this
    /// build cannot reproduce its schema.
    UnknownLegacyMigration(i64),
    /// A database records a migration as failed.
    FailedLegacyMigration(i64),
    /// The new database already has a migration the old one lacks, so the two
    /// schemas cannot be made identical for the copy.
    DestinationAhead(i64),
    /// Not imported yet, but a table to copy into already holds rows.
    DestinationNotEmpty(String),
    /// A legacy table has no counterpart in the new schema.
    MissingTable(String),
    /// Sequence state is not carried by a row copy, and the schema has none.
    UnsupportedSequence(String),
    ForeignKeyCycle(Vec<String>),
    RowCountMismatch {
        table: String,
        legacy: i64,
        copied: i64,
    },
}

impl MigrateError {
    /// Low-cardinality name for the span's `error.type`.
    fn kind(&self) -> &'static str {
        match self {
            MigrateError::PasswordFile { .. } => "password_file",
            MigrateError::Connect { .. } => "connect",
            MigrateError::Query { .. } => "query",
            MigrateError::Schema(_) => "schema",
            MigrateError::UnknownLegacyMigration(_) => "unknown_legacy_migration",
            MigrateError::FailedLegacyMigration(_) => "failed_legacy_migration",
            MigrateError::DestinationAhead(_) => "destination_ahead",
            MigrateError::DestinationNotEmpty(_) => "destination_not_empty",
            MigrateError::MissingTable(_) => "missing_table",
            MigrateError::UnsupportedSequence(_) => "unsupported_sequence",
            MigrateError::ForeignKeyCycle(_) => "foreign_key_cycle",
            MigrateError::RowCountMismatch { .. } => "row_count_mismatch",
        }
    }
}

impl fmt::Display for MigrateError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            MigrateError::PasswordFile { path, source } => write!(
                f,
                "legacy-database.password-file `{}` should be readable: {source}",
                path.display()
            ),
            MigrateError::Connect { database, source } => {
                write!(f, "the {database} database should be reachable: {source}")
            }
            MigrateError::Query { context, source } => write!(f, "{context}: {source}"),
            MigrateError::Schema(source) => {
                write!(f, "database migrations should apply: {source}")
            }
            MigrateError::UnknownLegacyMigration(version) => write!(
                f,
                "the legacy database has migration {version}, which this build does not embed; \
                 import with a build at least as new as the release that wrote it"
            ),
            MigrateError::FailedLegacyMigration(version) => write!(
                f,
                "migration {version} is recorded as failed; nothing was copied"
            ),
            MigrateError::DestinationAhead(version) => write!(
                f,
                "the new database already has migration {version}, which the legacy database \
                 lacks, so it cannot take a copy of it; nothing was copied"
            ),
            MigrateError::DestinationNotEmpty(table) => write!(
                f,
                "the new database has no import marker but `{table}` already holds rows; \
                 refusing to copy over existing data"
            ),
            MigrateError::MissingTable(table) => write!(
                f,
                "legacy table `{table}` does not exist in the new schema; nothing was copied"
            ),
            MigrateError::UnsupportedSequence(sequence) => write!(
                f,
                "the legacy database has sequence `{sequence}`, whose state a row copy does not \
                 carry; nothing was copied"
            ),
            MigrateError::ForeignKeyCycle(tables) => write!(
                f,
                "foreign keys between {tables:?} form a cycle, so no copy order satisfies them; \
                 nothing was copied"
            ),
            MigrateError::RowCountMismatch {
                table,
                legacy,
                copied,
            } => write!(
                f,
                "`{table}` has {legacy} rows in the legacy database but {copied} after the copy; \
                 the import was rolled back"
            ),
        }
    }
}

/// `main` reports errors through `Debug`; one line, like `StartupError`.
impl fmt::Debug for MigrateError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}

impl std::error::Error for MigrateError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            MigrateError::PasswordFile { source, .. } => Some(source),
            MigrateError::Connect { source, .. } | MigrateError::Query { source, .. } => {
                Some(source)
            }
            MigrateError::Schema(source) => Some(source),
            _ => None,
        }
    }
}

fn query_error(context: &'static str) -> impl FnOnce(sqlx::Error) -> MigrateError {
    move |source| MigrateError::Query { context, source }
}

/// What the legacy import step did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ImportOutcome {
    /// The marker was already there; the legacy database was not contacted.
    AlreadyImported,
    /// Rows copied per table, each verified against the legacy count.
    Imported(BTreeMap<String, i64>),
}

/// The `migrate` subcommand: legacy import (when configured), then schema.
pub async fn run(
    database: &DatabaseConfig,
    legacy: Option<&LegacyDatabase>,
) -> Result<(), MigrateError> {
    let mut destination = PgConnection::connect_with(&crate::database_connect_options(database))
        .await
        .map_err(|source| MigrateError::Connect {
            database: "new",
            source,
        })?;

    match legacy {
        Some(legacy) => {
            let password = std::fs::read_to_string(&legacy.password_file).map_err(|source| {
                MigrateError::PasswordFile {
                    path: legacy.password_file.clone(),
                    source,
                }
            })?;
            let source = PgConnectOptions::new()
                .host(&legacy.host)
                .port(legacy.port)
                .username(&legacy.user)
                .password(password.trim())
                .database(&legacy.name);
            step(
                "migrate.legacy_import",
                import_legacy(&mut destination, &source, &migrator()),
            )
            .await?;
        }
        None => tracing::info!("no legacy database configured; nothing to import"),
    }

    step("migrate.schema", apply_schema(&mut destination)).await?;
    Ok(())
}

/// One root span per step, with `error.type` on failure.
async fn step<T>(
    name: &'static str,
    work: impl Future<Output = Result<T, MigrateError>>,
) -> Result<T, MigrateError> {
    let span =
        tracing::info_span!("migrate.step", otel.name = name, error.type = tracing::field::Empty);
    async {
        let result = work.await;
        match &result {
            Ok(_) => tracing::info!(step = name, "migrate step finished"),
            Err(error) => {
                tracing::Span::current().record("error.type", error.kind());
                tracing::error!(step = name, error = %error, "migrate step failed");
            }
        }
        result
    }
    .instrument(span)
    .await
}

async fn apply_schema(destination: &mut PgConnection) -> Result<(), MigrateError> {
    migrator()
        .run(&mut *destination)
        .await
        .map_err(MigrateError::Schema)
}

/// Copy the legacy database into `destination`, once.
///
/// `embedded` is what this build can apply; the destination is migrated to the
/// subset of it the legacy database has, so both sides have one schema.
pub async fn import_legacy(
    destination: &mut PgConnection,
    legacy: &PgConnectOptions,
    embedded: &Migrator,
) -> Result<ImportOutcome, MigrateError> {
    if already_imported(destination).await? {
        tracing::info!("legacy database already imported; not contacting it");
        return Ok(ImportOutcome::AlreadyImported);
    }

    let mut legacy = open_snapshot(legacy).await?;
    align_schema(destination, &mut legacy, embedded).await?;
    if let Some(sequence) = sqlx::query_scalar::<_, String>(
        "SELECT sequencename::text FROM pg_sequences WHERE schemaname = 'public' LIMIT 1",
    )
    .fetch_optional(&mut legacy)
    .await
    .map_err(query_error("listing legacy sequences"))?
    {
        return Err(MigrateError::UnsupportedSequence(sequence));
    }
    let tables = copy_order(&mut legacy).await?;

    // Every table and the marker in one transaction: an import either happened
    // whole or left nothing, so a failed run can simply be run again.
    let mut transaction = destination
        .begin()
        .await
        .map_err(query_error("opening the import transaction"))?;
    let mut row_counts = BTreeMap::new();
    for table in &tables {
        let copied = copy_table(&mut legacy, &mut transaction, table).await?;
        tracing::info!(table = %table, rows = copied, "legacy table copied");
        row_counts.insert(table.clone(), copied);
    }
    sqlx::query(AssertSqlSafe(format!(
        "INSERT INTO {MARKER_TABLE} (row_counts) VALUES ($1)"
    )))
    .bind(sqlx::types::Json(&row_counts))
    .execute(&mut *transaction)
    .await
    .map_err(query_error("writing the import marker"))?;
    transaction
        .commit()
        .await
        .map_err(query_error("committing the import"))?;
    // The legacy snapshot wrote nothing; dropping its connection ends it.

    tracing::info!(
        tables = row_counts.len(),
        rows = row_counts.values().sum::<i64>(),
        "legacy database imported; row counts match"
    );
    Ok(ImportOutcome::Imported(row_counts))
}

/// Whether an earlier run committed an import, creating the marker table on
/// the way so the import transaction can write to it.
async fn already_imported(destination: &mut PgConnection) -> Result<bool, MigrateError> {
    sqlx::query(AssertSqlSafe(format!(
        "CREATE TABLE IF NOT EXISTS {MARKER_TABLE} (
            only_row BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (only_row),
            imported_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            row_counts JSONB NOT NULL
        )"
    )))
    .execute(&mut *destination)
    .await
    .map_err(query_error("creating the import marker table"))?;
    sqlx::query_scalar(AssertSqlSafe(format!(
        "SELECT EXISTS (SELECT 1 FROM {MARKER_TABLE})"
    )))
    .fetch_one(&mut *destination)
    .await
    .map_err(query_error("reading the import marker"))
}

/// Connect to the legacy database inside one snapshot — for the versions,
/// every table and every count — in a transaction that cannot write: the
/// legacy database is the rollback target.
async fn open_snapshot(legacy: &PgConnectOptions) -> Result<PgConnection, MigrateError> {
    let mut legacy =
        PgConnection::connect_with(legacy)
            .await
            .map_err(|source| MigrateError::Connect {
                database: "legacy",
                source,
            })?;
    sqlx::query("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY")
        .execute(&mut legacy)
        .await
        .map_err(query_error("opening the legacy snapshot"))?;

    let other_sessions: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM pg_stat_activity
         WHERE datname = current_database() AND pid <> pg_backend_pid()
           AND backend_type = 'client backend'",
    )
    .fetch_one(&mut legacy)
    .await
    .map_err(query_error("counting legacy sessions"))?;
    if other_sessions > 0 {
        tracing::warn!(
            other_sessions,
            "the legacy database has other sessions; anything written there after this \
             snapshot is not copied"
        );
    }
    Ok(legacy)
}

/// Migrate the destination to exactly the versions the legacy database has
/// applied, so that every table has the same columns on both sides.
async fn align_schema(
    destination: &mut PgConnection,
    legacy: &mut PgConnection,
    embedded: &Migrator,
) -> Result<(), MigrateError> {
    let legacy_versions = applied_versions(legacy).await?;
    for version in &legacy_versions {
        if !embedded.version_exists(*version) {
            return Err(MigrateError::UnknownLegacyMigration(*version));
        }
    }
    if let Some(ahead) = applied_versions(destination)
        .await?
        .difference(&legacy_versions)
        .next()
    {
        return Err(MigrateError::DestinationAhead(*ahead));
    }
    let shared: Vec<Migration> = embedded
        .iter()
        .filter(|migration| legacy_versions.contains(&migration.version))
        .cloned()
        .collect();
    Migrator::with_migrations(shared)
        .run(&mut *destination)
        .await
        .map_err(MigrateError::Schema)
}

/// Versions sqlx records as applied; empty when it has never run here.
async fn applied_versions(connection: &mut PgConnection) -> Result<BTreeSet<i64>, MigrateError> {
    let exists: bool = sqlx::query_scalar("SELECT to_regclass($1) IS NOT NULL")
        .bind(format!("public.{SQLX_MIGRATIONS_TABLE}"))
        .fetch_one(&mut *connection)
        .await
        .map_err(query_error("looking for the migrations table"))?;
    if !exists {
        return Ok(BTreeSet::new());
    }
    let rows = sqlx::query(AssertSqlSafe(format!(
        "SELECT version, success FROM {SQLX_MIGRATIONS_TABLE}"
    )))
    .fetch_all(&mut *connection)
    .await
    .map_err(query_error("reading applied migrations"))?;
    let mut versions = BTreeSet::new();
    for row in rows {
        let version: i64 = row.get("version");
        if !row.get::<bool, _>("success") {
            return Err(MigrateError::FailedLegacyMigration(version));
        }
        versions.insert(version);
    }
    Ok(versions)
}

/// The legacy tables to copy, parents before the tables that reference them,
/// so every foreign key is checked as its rows arrive.
async fn copy_order(legacy: &mut PgConnection) -> Result<Vec<String>, MigrateError> {
    let tables: BTreeSet<String> = sqlx::query_scalar::<_, String>(
        "SELECT tablename::text FROM pg_tables WHERE schemaname = 'public'",
    )
    .fetch_all(&mut *legacy)
    .await
    .map_err(query_error("listing legacy tables"))?
    .into_iter()
    .filter(|table| table != SQLX_MIGRATIONS_TABLE && table != MARKER_TABLE)
    .collect();

    let edges = sqlx::query(
        "SELECT child.relname::text AS child, parent.relname::text AS parent
         FROM pg_constraint
         JOIN pg_class child ON child.oid = conrelid
         JOIN pg_class parent ON parent.oid = confrelid
         WHERE contype = 'f' AND connamespace = 'public'::regnamespace
           AND conrelid <> confrelid",
    )
    .fetch_all(&mut *legacy)
    .await
    .map_err(query_error("listing legacy foreign keys"))?;
    let mut parents: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    for edge in edges {
        parents
            .entry(edge.get("child"))
            .or_default()
            .insert(edge.get("parent"));
    }
    order_by_dependencies(tables, &parents)
}

/// Kahn's algorithm, in name order among tables that are ready together.
fn order_by_dependencies(
    mut remaining: BTreeSet<String>,
    parents: &BTreeMap<String, BTreeSet<String>>,
) -> Result<Vec<String>, MigrateError> {
    let mut ordered = Vec::with_capacity(remaining.len());
    while !remaining.is_empty() {
        let ready: Vec<String> = remaining
            .iter()
            .filter(|table| {
                parents
                    .get(*table)
                    .is_none_or(|needs| needs.iter().all(|parent| !remaining.contains(parent)))
            })
            .cloned()
            .collect();
        if ready.is_empty() {
            return Err(MigrateError::ForeignKeyCycle(
                remaining.into_iter().collect(),
            ));
        }
        for table in ready {
            remaining.remove(&table);
            ordered.push(table);
        }
    }
    Ok(ordered)
}

/// Every dynamic statement here is built from this and constants only: the
/// identifiers come from the legacy catalog and are always quoted, which is
/// what the `AssertSqlSafe` wrappers below assert.
fn quote_identifier(identifier: &str) -> String {
    format!("\"{}\"", identifier.replace('"', "\"\""))
}

/// Stream one table across and return its verified row count.
async fn copy_table(
    legacy: &mut PgConnection,
    destination: &mut PgConnection,
    table: &str,
) -> Result<i64, MigrateError> {
    let quoted = quote_identifier(table);
    let exists: bool = sqlx::query_scalar("SELECT to_regclass($1) IS NOT NULL")
        .bind(format!("public.{quoted}"))
        .fetch_one(&mut *destination)
        .await
        .map_err(query_error("looking for a table in the new schema"))?;
    if !exists {
        return Err(MigrateError::MissingTable(table.to_string()));
    }
    let occupied: bool = sqlx::query_scalar(AssertSqlSafe(format!(
        "SELECT EXISTS (SELECT 1 FROM {quoted})"
    )))
    .fetch_one(&mut *destination)
    .await
    .map_err(query_error("checking a table is empty"))?;
    if occupied {
        return Err(MigrateError::DestinationNotEmpty(table.to_string()));
    }

    // Named explicitly, so the two sides agree on order whatever each side's
    // physical column order is. Generated columns are computed, not copied.
    let columns = sqlx::query_scalar::<_, String>(
        "SELECT attname::text FROM pg_attribute
         WHERE attrelid = to_regclass($1) AND attnum > 0 AND NOT attisdropped
           AND attgenerated = ''
         ORDER BY attnum",
    )
    .bind(format!("public.{quoted}"))
    .fetch_all(&mut *legacy)
    .await
    .map_err(query_error("listing a legacy table's columns"))?
    .iter()
    .map(|column| quote_identifier(column))
    .collect::<Vec<_>>()
    .join(", ");

    let legacy_rows: i64 =
        sqlx::query_scalar(AssertSqlSafe(format!("SELECT count(*) FROM {quoted}")))
            .fetch_one(&mut *legacy)
            .await
            .map_err(query_error("counting a legacy table"))?;

    let mut writer = destination
        .copy_in_raw(&format!(
            "COPY {quoted} ({columns}) FROM STDIN (FORMAT binary)"
        ))
        .await
        .map_err(query_error("starting a table copy"))?;
    {
        let mut reader = legacy
            .copy_out_raw(&format!(
                "COPY {quoted} ({columns}) TO STDOUT (FORMAT binary)"
            ))
            .await
            .map_err(query_error("reading a legacy table"))?;
        while let Some(chunk) = reader
            .try_next()
            .await
            .map_err(query_error("reading a legacy table"))?
        {
            writer
                .send(chunk)
                .await
                .map_err(query_error("writing a copied table"))?;
        }
    }
    writer
        .finish()
        .await
        .map_err(query_error("finishing a table copy"))?;

    let copied: i64 = sqlx::query_scalar(AssertSqlSafe(format!("SELECT count(*) FROM {quoted}")))
        .fetch_one(&mut *destination)
        .await
        .map_err(query_error("counting a copied table"))?;
    if copied != legacy_rows {
        return Err(MigrateError::RowCountMismatch {
            table: table.to_string(),
            legacy: legacy_rows,
            copied,
        });
    }
    Ok(copied)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tables(names: &[&str]) -> BTreeSet<String> {
        names.iter().map(|name| (*name).to_string()).collect()
    }

    #[test]
    fn parents_are_copied_before_the_tables_that_reference_them() {
        let parents = BTreeMap::from([
            ("stroke_batches".to_string(), tables(&["pages"])),
            ("user_tool_presets".to_string(), tables(&["user_settings"])),
        ]);
        let ordered = order_by_dependencies(
            tables(&[
                "pages",
                "stroke_batches",
                "user_settings",
                "user_tool_presets",
            ]),
            &parents,
        )
        .expect("an acyclic schema orders");
        let position = |name: &str| ordered.iter().position(|table| table == name).unwrap();
        assert!(position("pages") < position("stroke_batches"));
        assert!(position("user_settings") < position("user_tool_presets"));
        assert_eq!(ordered.len(), 4);
    }

    #[test]
    fn a_foreign_key_cycle_is_refused() {
        let parents = BTreeMap::from([
            ("a".to_string(), tables(&["b"])),
            ("b".to_string(), tables(&["a"])),
        ]);
        let error =
            order_by_dependencies(tables(&["a", "b"]), &parents).expect_err("a cycle has no order");
        assert_eq!(error.kind(), "foreign_key_cycle");
    }

    #[test]
    fn identifiers_are_quoted() {
        assert_eq!(quote_identifier("pages"), "\"pages\"");
        assert_eq!(quote_identifier("odd\"name"), "\"odd\"\"name\"");
    }
}
