use std::{
    fs::{self, OpenOptions},
    io::{ErrorKind, Write},
    os::unix::fs::OpenOptionsExt,
    path::Path,
};

use argon2::{
    Argon2,
    password_hash::{PasswordHasher, PasswordVerifier},
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};

use crate::{
    Error,
    db::{hex, now_ms},
};

// Without l, o, 0 and 1, and 32 long so each random byte maps to a character without bias.
const CODE_ALPHABET: &[u8] = b"abcdefghijkmnpqrstuvwxyz23456789";

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct User {
    pub id: i64,
    pub name: String,
    pub is_admin: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Account {
    #[serde(flatten)]
    pub user: User,
    created_at: i64,
}

/// Reads the join code from `path`, first writing a new one that only the owner can read.
pub fn join_code(path: &Path) -> Result<String, Error> {
    let code = match fs::read_to_string(path) {
        Ok(code) => code.trim().to_owned(),
        Err(e) if e.kind() == ErrorKind::NotFound => {
            let mut bytes = [0u8; 8];
            getrandom::fill(&mut bytes)?;
            let code: String = bytes
                .iter()
                .map(|b| CODE_ALPHABET[usize::from(b % 32)] as char)
                .collect();
            if let Some(dir) = path.parent() {
                fs::create_dir_all(dir)?;
            }
            OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(path)?
                .write_all(format!("{code}\n").as_bytes())?;
            code
        }
        Err(e) => return Err(format!("{}: {e}", path.display()).into()),
    };
    if code.is_empty() {
        return Err(format!("{} is empty", path.display()).into());
    }
    Ok(code)
}

/// Compares digests so the time taken says nothing about how much of `a` matched.
pub fn same_secret(a: &str, b: &str) -> bool {
    Sha256::digest(a)
        .iter()
        .zip(Sha256::digest(b))
        .fold(0, |diff, (x, y)| diff | (x ^ y))
        == 0
}

pub fn hash_password(password: &str) -> Result<String, Error> {
    Ok(Argon2::default()
        .hash_password(password.as_bytes())
        .map_err(|e| e.to_string())?
        .to_string())
}

pub fn verify_password(password: &str, hash: &str) -> bool {
    Argon2::default()
        .verify_password(password.as_bytes(), hash)
        .is_ok()
}

fn user_row(row: &rusqlite::Row) -> rusqlite::Result<User> {
    Ok(User {
        id: row.get(0)?,
        name: row.get(1)?,
        is_admin: row.get(2)?,
    })
}

/// Adds `name` unless the name is taken, matching case-insensitively. The first user becomes the
/// admin, as does anyone joining while no admin is left.
pub fn create_user(
    conn: &Connection,
    name: &str,
    password_hash: &str,
) -> rusqlite::Result<Option<User>> {
    conn.query_row(
        "INSERT INTO users (name, password_hash, is_admin, created_at)
         SELECT ?1, ?2, NOT EXISTS (SELECT 1 FROM users WHERE is_admin), ?3 WHERE true
         ON CONFLICT (name) DO NOTHING
         RETURNING id, name, is_admin",
        params![name, password_hash, now_ms()],
        user_row,
    )
    .optional()
}

/// The user called `name` with their password hash, which is None until they have a password.
pub fn find(conn: &Connection, name: &str) -> rusqlite::Result<Option<(User, Option<String>)>> {
    conn.query_row(
        "SELECT id, name, is_admin, password_hash FROM users WHERE name = ?1",
        [name],
        |row| Ok((user_row(row)?, row.get(3)?)),
    )
    .optional()
}

fn token_hash(token: &str) -> Vec<u8> {
    Sha256::digest(token.as_bytes()).to_vec()
}

/// Starts a session for `user`, returning its token. Only its hash is stored.
pub fn create_session(conn: &Connection, user: i64) -> Result<String, Error> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes)?;
    let token = hex(&bytes);
    conn.execute(
        "INSERT INTO sessions (token_hash, user_id, created_at) VALUES (?1, ?2, ?3)",
        params![token_hash(&token), user, now_ms()],
    )?;
    Ok(token)
}

pub fn authenticate(conn: &Connection, token: &str) -> rusqlite::Result<Option<User>> {
    conn.query_row(
        "SELECT u.id, u.name, u.is_admin FROM sessions s JOIN users u ON u.id = s.user_id
         WHERE s.token_hash = ?1",
        [token_hash(token)],
        user_row,
    )
    .optional()
}

pub fn end_session(conn: &Connection, token: &str) -> rusqlite::Result<()> {
    conn.execute(
        "DELETE FROM sessions WHERE token_hash = ?1",
        [token_hash(token)],
    )?;
    Ok(())
}

pub fn accounts(conn: &Connection) -> rusqlite::Result<Vec<Account>> {
    conn.prepare("SELECT id, name, is_admin, created_at FROM users ORDER BY name")?
        .query_map([], |row| {
            Ok(Account {
                user: user_row(row)?,
                created_at: row.get(3)?,
            })
        })?
        .collect()
}

/// Removes `user` with their sessions and reading history, so a later user reusing the id starts
/// clean.
pub fn delete_user(conn: &mut Connection, user: i64) -> rusqlite::Result<bool> {
    let tx = conn.transaction()?;
    for table in ["sessions", "positions", "days"] {
        tx.execute(&format!("DELETE FROM {table} WHERE user_id = ?1"), [user])?;
    }
    let deleted = tx.execute("DELETE FROM users WHERE id = ?1", [user])? > 0;
    tx.commit()?;
    Ok(deleted)
}

/// Replaces `user`'s password and signs them out everywhere.
pub fn set_password(
    conn: &mut Connection,
    user: i64,
    password_hash: &str,
) -> rusqlite::Result<bool> {
    let tx = conn.transaction()?;
    let found = tx.execute(
        "UPDATE users SET password_hash = ?2 WHERE id = ?1",
        params![user, password_hash],
    )? > 0;
    tx.execute("DELETE FROM sessions WHERE user_id = ?1", [user])?;
    tx.commit()?;
    Ok(found)
}

pub fn make_admin(conn: &Connection, name: &str) -> rusqlite::Result<bool> {
    Ok(conn.execute("UPDATE users SET is_admin = 1 WHERE name = ?1", [name])? > 0)
}
