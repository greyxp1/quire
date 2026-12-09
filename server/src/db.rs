use std::{fmt::Write, fs, path::Path};

use rusqlite::Connection;

use crate::Error;

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS users (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE COLLATE NOCASE,
    password_hash TEXT NOT NULL,
    is_admin INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash BLOB PRIMARY KEY,
    user_id INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS sessions_user ON sessions (user_id);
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
CREATE TABLE IF NOT EXISTS states (
    user_id INTEGER NOT NULL,
    book_id TEXT NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (user_id, book_id)
);
";

/// WAL lets the CLI change users while the server is running.
pub fn open(data_dir: &Path) -> Result<Connection, Error> {
    fs::create_dir_all(data_dir)?;
    let conn = Connection::open(data_dir.join("quire.db"))?;
    conn.pragma_update_and_check(None, "journal_mode", "wal", |_| Ok(()))?;
    conn.execute_batch(SCHEMA)?;
    Ok(conn)
}

pub fn now_ms() -> i64 {
    jiff::Timestamp::now().as_millisecond()
}

pub fn hex(bytes: &[u8]) -> String {
    bytes
        .iter()
        .fold(String::with_capacity(bytes.len() * 2), |mut s, b| {
            let _ = write!(s, "{b:02x}");
            s
        })
}
