use std::{fmt::Write, fs, path::Path};

use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};

use crate::Error;

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS users (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    token_hash BLOB UNIQUE
);
CREATE TABLE IF NOT EXISTS books (
    id TEXT PRIMARY KEY,
    rel_path TEXT NOT NULL,
    size INTEGER NOT NULL,
    mtime_ms INTEGER NOT NULL,
    epub_hash TEXT NOT NULL,
    title TEXT,
    author TEXT,
    cover BLOB,
    cover_mime TEXT,
    cover_hash TEXT
);
CREATE TABLE IF NOT EXISTS positions (
    user_id INTEGER NOT NULL,
    book_id TEXT NOT NULL,
    chapter_index INTEGER NOT NULL,
    block_index INTEGER NOT NULL,
    scroll_offset INTEGER NOT NULL,
    progress REAL NOT NULL,
    chapter_href TEXT,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (user_id, book_id)
);
CREATE TABLE IF NOT EXISTS days (
    user_id INTEGER NOT NULL,
    book_id TEXT NOT NULL,
    day TEXT NOT NULL,
    started_at INTEGER NOT NULL,
    ended_at INTEGER NOT NULL,
    active_ms INTEGER NOT NULL,
    reading_ms INTEGER NOT NULL,
    words_read INTEGER NOT NULL,
    start_chapter INTEGER NOT NULL,
    end_chapter INTEGER NOT NULL,
    PRIMARY KEY (user_id, book_id, day)
);
";

#[derive(Clone, Serialize)]
pub struct User {
    pub id: i64,
    pub name: String,
}

/// WAL lets the CLI change users while the server is running.
pub fn open(data_dir: &Path) -> Result<Connection, Error> {
    fs::create_dir_all(data_dir)?;
    let conn = Connection::open(data_dir.join("quire.db"))?;
    conn.pragma_update_and_check(None, "journal_mode", "wal", |_| Ok(()))?;
    conn.execute_batch(SCHEMA)?;
    Ok(conn)
}

pub fn hex(bytes: &[u8]) -> String {
    bytes
        .iter()
        .fold(String::with_capacity(bytes.len() * 2), |mut s, b| {
            let _ = write!(s, "{b:02x}");
            s
        })
}

fn token_hash(token: &str) -> Vec<u8> {
    Sha256::digest(token.as_bytes()).to_vec()
}

/// Creates `name` or replaces their token, returning the new token. Only its hash is stored.
pub fn invite(conn: &Connection, name: &str) -> Result<String, Error> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes)?;
    let token = hex(&bytes);
    conn.execute(
        "INSERT INTO users (name, token_hash) VALUES (?1, ?2)
         ON CONFLICT (name) DO UPDATE SET token_hash = excluded.token_hash",
        params![name, token_hash(&token)],
    )?;
    Ok(token)
}

/// Names with whether each still has a token.
pub fn users(conn: &Connection) -> rusqlite::Result<Vec<(String, bool)>> {
    conn.prepare("SELECT name, token_hash IS NOT NULL FROM users ORDER BY name")?
        .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

pub fn revoke(conn: &Connection, name: &str) -> rusqlite::Result<bool> {
    Ok(conn.execute("UPDATE users SET token_hash = NULL WHERE name = ?1", [name])? > 0)
}

pub fn authenticate(conn: &Connection, token: &str) -> rusqlite::Result<Option<User>> {
    conn.query_row(
        "SELECT id, name FROM users WHERE token_hash = ?1",
        [token_hash(token)],
        |row| {
            Ok(User {
                id: row.get(0)?,
                name: row.get(1)?,
            })
        },
    )
    .optional()
}
