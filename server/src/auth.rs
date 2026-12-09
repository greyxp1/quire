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

fn account_row(row: &rusqlite::Row) -> rusqlite::Result<Account> {
    Ok(Account {
        user: user_row(row)?,
        created_at: row.get(3)?,
    })
}

/// Adds `name` unless the name is taken, matching case-insensitively. Anyone added while no admin
/// is left becomes one.
pub fn create_user(
    conn: &Connection,
    name: &str,
    password_hash: &str,
    admin: bool,
) -> rusqlite::Result<Option<Account>> {
    conn.query_row(
        "INSERT INTO users (name, password_hash, is_admin, created_at)
         SELECT ?1, ?2, ?3 OR NOT EXISTS (SELECT 1 FROM users WHERE is_admin), ?4 WHERE true
         ON CONFLICT (name) DO NOTHING
         RETURNING id, name, is_admin, created_at",
        params![name, password_hash, admin, now_ms()],
        account_row,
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
        .query_map([], account_row)?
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

/// Replaces `user`'s password and signs them out everywhere except the session using `keep`.
pub fn set_password(
    conn: &mut Connection,
    user: i64,
    password_hash: &str,
    keep: Option<&str>,
) -> rusqlite::Result<bool> {
    let tx = conn.transaction()?;
    let found = tx.execute(
        "UPDATE users SET password_hash = ?2 WHERE id = ?1",
        params![user, password_hash],
    )? > 0;
    tx.execute(
        "DELETE FROM sessions WHERE user_id = ?1 AND token_hash IS NOT ?2",
        params![user, keep.map(token_hash)],
    )?;
    tx.commit()?;
    Ok(found)
}

pub fn make_admin(conn: &Connection, name: &str) -> rusqlite::Result<bool> {
    Ok(conn.execute("UPDATE users SET is_admin = 1 WHERE name = ?1", [name])? > 0)
}
