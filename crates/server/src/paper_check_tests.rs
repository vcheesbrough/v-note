//! The paper CHECK constraints against `protocol::Paper::ALL` (#280).
//!
//! `pages.paper` and `page_thumbnails.paper` each carry a CHECK listing the
//! paper wire values by hand. These helpers test the constraint **in force on a
//! fully migrated database**, never a migration's text: a shipped migration is
//! immutable, so a new paper arrives as a new migration that replaces the
//! CHECK, and this must keep passing (or failing) whichever migration wrote it.
//! Compiled only with the `postgres-tests` feature; the per-table tests live in
//! `realtime/store/postgres_tests.rs` and `thumbnails/postgres_tests.rs`.

use std::collections::BTreeSet;

use protocol::Paper;
use sqlx::PgPool;

/// A paper no version of Sovereign Notes has had.
const MADE_UP_PAPER: &str = "ruled-margin-huge";

/// Assert `table`'s paper CHECK admits exactly `Paper::ALL`.
///
/// `insert` is one `INSERT` into `table` whose only parameter, `$1`, is the
/// paper; each runs in its own rolled-back transaction, so one statement serves
/// every value. Three checks, all reported together naming the table and value:
///
/// 1. every `Paper::ALL` wire value inserts;
/// 2. a made-up paper is rejected, as a CHECK violation;
/// 3. the CHECK on `paper` lists no value `Paper::ALL` lacks — a retired paper
///    the constraint still admits is something no insert of a known value can
///    find, so this reads the definition Postgres holds (`pg_get_constraintdef`).
pub(crate) async fn assert_paper_check_matches_paper_all(
    pool: &PgPool,
    table: &str,
    insert: &'static str,
) {
    let mut failures = Vec::new();

    for paper in Paper::ALL {
        let wire = paper.wire_value();
        match try_insert(pool, insert, wire).await {
            Ok(()) => {}
            Err(sqlx::Error::Database(error)) if error.is_check_violation() => {
                failures.push(format!(
                    "{table} rejects paper {wire:?}, which Paper::ALL has \
                     (add a migration widening its paper CHECK): {error}"
                ))
            }
            Err(error) => failures.push(format!(
                "{table}: the fixture insert for paper {wire:?} failed, not on a CHECK \
                 (fix the test's INSERT): {error}"
            )),
        }
    }

    assert!(
        Paper::from_wire(MADE_UP_PAPER).is_none(),
        "{MADE_UP_PAPER:?} became a real paper; pick another made-up value"
    );
    match try_insert(pool, insert, MADE_UP_PAPER).await {
        Ok(()) => failures.push(format!(
            "{table} accepts made-up paper {MADE_UP_PAPER:?}: its paper CHECK is missing"
        )),
        Err(sqlx::Error::Database(error)) if error.is_check_violation() => {}
        Err(error) => failures.push(format!(
            "{table} rejects made-up paper {MADE_UP_PAPER:?}, but not by a CHECK: {error}"
        )),
    }

    let constraints: Vec<(String, String)> = sqlx::query_as(
        "SELECT conname::text, pg_get_constraintdef(oid) FROM pg_constraint \
         WHERE conrelid = $1::text::regclass AND contype = 'c' \
         AND pg_get_constraintdef(oid) LIKE '%paper%' ORDER BY conname",
    )
    .bind(table)
    .fetch_all(pool)
    .await
    .expect("constraints should load");
    let vocabulary: BTreeSet<&str> = Paper::ALL.iter().map(|paper| paper.wire_value()).collect();
    if constraints.is_empty() {
        failures.push(format!("{table} has no CHECK constraint on paper"));
    }
    for (name, definition) in &constraints {
        for literal in quoted_literals(definition) {
            if !vocabulary.contains(literal.as_str()) {
                failures.push(format!(
                    "{table} CHECK {name} admits paper {literal:?}, which Paper::ALL lacks"
                ));
            }
        }
    }

    assert!(
        failures.is_empty(),
        "{table}'s paper CHECK drifted from Paper::ALL:\n  {}",
        failures.join("\n  ")
    );
}

async fn try_insert(pool: &PgPool, insert: &'static str, paper: &str) -> Result<(), sqlx::Error> {
    let mut tx = pool.begin().await.expect("transaction should begin");
    let result = sqlx::query(insert).bind(paper).execute(&mut *tx).await;
    tx.rollback().await.expect("transaction should roll back");
    result.map(|_| ())
}

/// The single-quoted SQL string literals in `definition`, `''` unescaped.
fn quoted_literals(definition: &str) -> Vec<String> {
    let mut literals = Vec::new();
    let mut chars = definition.chars().peekable();
    while let Some(c) = chars.next() {
        if c != '\'' {
            continue;
        }
        let mut literal = String::new();
        while let Some(c) = chars.next() {
            if c == '\'' {
                if chars.peek() == Some(&'\'') {
                    chars.next();
                    literal.push('\'');
                } else {
                    break;
                }
            } else {
                literal.push(c);
            }
        }
        literals.push(literal);
    }
    literals
}

#[test]
fn quoted_literals_reads_postgres_in_list_definitions() {
    assert_eq!(
        quoted_literals(
            "CHECK ((paper = ANY (ARRAY['none'::text, 'ruled-wide'::text, 'it''s'::text])))"
        ),
        ["none", "ruled-wide", "it's"]
    );
    assert!(quoted_literals("CHECK ((paper IS NOT NULL))").is_empty());
}
