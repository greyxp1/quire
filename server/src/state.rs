use std::collections::BTreeMap;

use jiff::{SignedDuration, Timestamp, tz::TimeZone};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

use crate::{db::now_ms, http::ApiError};

const VERSION: u32 = 1;
const MIN_WPM: f64 = 30.0;
const MAX_WPM: f64 = 1200.0;
const SPEED_DECAY: f64 = 0.85;
const MIN_SPEED_MS: i64 = 120_000;

/// A book's sidecar as the app writes it, with the chapter's href so other readers can place it.
#[derive(Serialize, Deserialize)]
pub struct State {
    pub version: u32,
    pub position: Option<Position>,
    #[serde(default)]
    pub days: Vec<Day>,
    /// When the server last changed this state, as in the book list's `stateUpdatedAt`.
    #[serde(rename = "updatedAt", default, skip_deserializing)]
    pub updated_at: Option<i64>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Position {
    pub chapter_index: i64,
    pub block_index: i64,
    pub offset: i64,
    pub progress: f64,
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub chapter_href: Option<String>,
}

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Day {
    pub started_at: i64,
    pub ended_at: i64,
    pub active_ms: i64,
    pub reading_ms: i64,
    pub words_read: i64,
    pub start_chapter: i64,
    pub end_chapter: i64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Stats {
    user_id: i64,
    name: String,
    chapter_index: Option<i64>,
    progress: Option<f64>,
    total_active_ms: i64,
    total_words: i64,
    wpm: Option<f64>,
    last_read_at: Option<i64>,
}

pub fn load(conn: &Connection, user: i64, book: &str) -> rusqlite::Result<State> {
    let position = conn
        .query_row(
            "SELECT chapter_index, block_index, scroll_offset, progress, updated_at, chapter_href
             FROM positions WHERE user_id = ?1 AND book_id = ?2",
            params![user, book],
            |row| {
                Ok(Position {
                    chapter_index: row.get(0)?,
                    block_index: row.get(1)?,
                    offset: row.get(2)?,
                    progress: row.get(3)?,
                    updated_at: row.get(4)?,
                    chapter_href: row.get(5)?,
                })
            },
        )
        .optional()?;
    Ok(State {
        version: VERSION,
        position,
        days: days(conn, user, book)?,
        updated_at: conn
            .query_row(
                "SELECT updated_at FROM states WHERE user_id = ?1 AND book_id = ?2",
                params![user, book],
                |row| row.get(0),
            )
            .optional()?,
    })
}

/// Keeps the newer position and each day's largest counts, so sending the same state again
/// changes nothing.
pub fn merge(
    conn: &mut Connection,
    user: i64,
    book: &str,
    incoming: State,
    tz: &TimeZone,
) -> Result<State, ApiError> {
    if incoming.version != VERSION {
        return Err(ApiError::BadRequest(format!(
            "unsupported version {}",
            incoming.version
        )));
    }
    let mut by_day = BTreeMap::new();
    for day in incoming.days {
        let key = reading_day(day.started_at, tz)?;
        let merged = by_day.get(&key).map_or(day, |d| sum(*d, day));
        by_day.insert(key, merged);
    }
    let tx = conn.transaction()?;
    let mut changed = false;
    if let Some(p) = incoming.position {
        changed |= tx.execute(
            "INSERT INTO positions (user_id, book_id, chapter_index, block_index, scroll_offset, progress, updated_at, chapter_href)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT (user_id, book_id) DO UPDATE SET
                 chapter_index = excluded.chapter_index, block_index = excluded.block_index,
                 scroll_offset = excluded.scroll_offset, progress = excluded.progress,
                 updated_at = excluded.updated_at, chapter_href = excluded.chapter_href
             WHERE excluded.updated_at > positions.updated_at",
            params![user, book, p.chapter_index, p.block_index, p.offset, p.progress, p.updated_at, p.chapter_href],
        )? > 0;
    }
    for (key, theirs) in by_day {
        let ours = tx
            .query_row(
                &format!("SELECT {DAY_COLUMNS} FROM days WHERE user_id = ?1 AND book_id = ?2 AND day = ?3"),
                params![user, book, key],
                day_row,
            )
            .optional()?;
        let d = ours.map_or(theirs, |ours| larger(ours, theirs));
        if Some(d) != ours {
            changed = true;
            tx.execute(
                "INSERT OR REPLACE INTO days (user_id, book_id, day, started_at, ended_at, active_ms, reading_ms, words_read, start_chapter, end_chapter)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                params![user, book, key, d.started_at, d.ended_at, d.active_ms, d.reading_ms, d.words_read, d.start_chapter, d.end_chapter],
            )?;
        }
    }
    // Stamps only grow, so two changes within a millisecond still look different to clients.
    if changed {
        tx.execute(
            "INSERT INTO states (user_id, book_id, updated_at) VALUES (?1, ?2, ?3)
             ON CONFLICT (user_id, book_id) DO UPDATE SET
                 updated_at = MAX(excluded.updated_at, states.updated_at + 1)",
            params![user, book, now_ms()],
        )?;
    }
    let state = load(&tx, user, book)?;
    tx.commit()?;
    Ok(state)
}

/// Every reader of `book`, most recent first.
pub fn stats(conn: &Connection, book: &str) -> rusqlite::Result<Vec<Stats>> {
    let mut stats = conn
        .prepare(
            "SELECT u.id, u.name, p.chapter_index, p.progress, p.updated_at FROM users u
             LEFT JOIN positions p ON p.user_id = u.id AND p.book_id = ?1
             WHERE p.user_id IS NOT NULL OR u.id IN (SELECT user_id FROM days WHERE book_id = ?1)",
        )?
        .query_map([book], |row| {
            Ok(Stats {
                user_id: row.get(0)?,
                name: row.get(1)?,
                chapter_index: row.get(2)?,
                progress: row.get(3)?,
                total_active_ms: 0,
                total_words: 0,
                wpm: None,
                last_read_at: row.get(4)?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for s in &mut stats {
        let mut days = days(conn, s.user_id, book)?;
        days.reverse();
        s.total_active_ms = days.iter().map(|d| d.active_ms).sum();
        s.total_words = days.iter().map(|d| d.words_read).sum();
        s.wpm = weighted_wpm(&days);
        s.last_read_at = s.last_read_at.max(days.first().map(|d| d.ended_at));
    }
    stats.sort_by_key(|s| std::cmp::Reverse(s.last_read_at));
    Ok(stats)
}

/// Like the app's reading speed, newer days weigh more and days outside a plausible speed are
/// left out. `days` are ordered newest first.
fn weighted_wpm(days: &[Day]) -> Option<f64> {
    let samples: Vec<_> = days
        .iter()
        .filter(|d| {
            d.reading_ms > 0
                && (MIN_WPM..=MAX_WPM)
                    .contains(&(d.words_read as f64 / d.reading_ms as f64 * 60_000.0))
        })
        .collect();
    if samples.iter().map(|d| d.reading_ms).sum::<i64>() < MIN_SPEED_MS {
        return None;
    }
    let (mut words, mut ms, mut weight) = (0.0, 0.0, 1.0);
    for d in samples {
        words += d.words_read as f64 * weight;
        ms += d.reading_ms as f64 * weight;
        weight *= SPEED_DECAY;
    }
    Some(words / ms * 60_000.0)
}

const DAY_COLUMNS: &str =
    "started_at, ended_at, active_ms, reading_ms, words_read, start_chapter, end_chapter";

fn day_row(row: &rusqlite::Row) -> rusqlite::Result<Day> {
    Ok(Day {
        started_at: row.get(0)?,
        ended_at: row.get(1)?,
        active_ms: row.get(2)?,
        reading_ms: row.get(3)?,
        words_read: row.get(4)?,
        start_chapter: row.get(5)?,
        end_chapter: row.get(6)?,
    })
}

fn days(conn: &Connection, user: i64, book: &str) -> rusqlite::Result<Vec<Day>> {
    conn.prepare(&format!(
        "SELECT {DAY_COLUMNS} FROM days WHERE user_id = ?1 AND book_id = ?2 ORDER BY started_at"
    ))?
    .query_map(params![user, book], day_row)?
    .collect()
}

/// Days start at 6 AM in the server's time zone, matching the app's reading days.
fn reading_day(at: i64, tz: &TimeZone) -> Result<String, ApiError> {
    let day = Timestamp::from_millisecond(at)
        .and_then(|t| tz.to_datetime(t).checked_sub(SignedDuration::from_hours(6)));
    Ok(day
        .map_err(|e| ApiError::BadRequest(e.to_string()))?
        .date()
        .to_string())
}

fn span(a: Day, b: Day) -> Day {
    Day {
        started_at: a.started_at.min(b.started_at),
        ended_at: a.ended_at.max(b.ended_at),
        start_chapter: if b.started_at < a.started_at {
            b.start_chapter
        } else {
            a.start_chapter
        },
        end_chapter: if b.ended_at > a.ended_at {
            b.end_chapter
        } else {
            a.end_chapter
        },
        ..a
    }
}

fn sum(a: Day, b: Day) -> Day {
    Day {
        active_ms: a.active_ms + b.active_ms,
        reading_ms: a.reading_ms + b.reading_ms,
        words_read: a.words_read + b.words_read,
        ..span(a, b)
    }
}

// Words and reading time stay paired so speed estimates never mix two devices' counts.
fn larger(a: Day, b: Day) -> Day {
    let reading = if b.words_read > a.words_read { b } else { a };
    Day {
        active_ms: a.active_ms.max(b.active_ms),
        reading_ms: reading.reading_ms,
        words_read: reading.words_read,
        ..span(a, b)
    }
}
