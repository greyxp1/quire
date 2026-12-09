mod auth;
mod books;
mod db;
mod http;
mod state;
#[cfg(test)]
mod tests;

use std::{
    collections::HashMap,
    env, fs,
    io::{self, BufRead},
    path::PathBuf,
    process::ExitCode,
};

const USAGE: &str = "\
Usage:
  quire-server serve [--listen ADDR] [--data-dir DIR] [--books-dir DIR]
  quire-server add-user NAME [--admin] [--data-dir DIR]
  quire-server set-password NAME [--data-dir DIR]

Options fall back to QUIRE_LISTEN, QUIRE_DATA_DIR and QUIRE_BOOKS_DIR, then to 127.0.0.1:8080,
/var/lib/quire and the books folder in the data directory. add-user and set-password read the
password from standard input, and set-password signs NAME out everywhere.
";

type Error = Box<dyn std::error::Error + Send + Sync>;

fn main() -> ExitCode {
    match run(env::args().skip(1), io::stdin().lock()) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("quire-server: {e}");
            ExitCode::FAILURE
        }
    }
}

fn run(mut args: impl Iterator<Item = String>, mut input: impl BufRead) -> Result<(), Error> {
    let command = args.next().unwrap_or_default();
    if matches!(command.as_str(), "help" | "-h" | "--help") {
        print!("{USAGE}");
        return Ok(());
    }
    let mut name = None;
    let mut admin = false;
    let mut opts = HashMap::new();
    while let Some(arg) = args.next() {
        match arg.strip_prefix("--") {
            Some("admin") if command == "add-user" => admin = true,
            Some(key) => {
                let (key, value) = match key.split_once('=') {
                    Some((key, value)) => (key.to_owned(), value.to_owned()),
                    None => (
                        key.to_owned(),
                        args.next().ok_or(format!("--{key} needs a value"))?,
                    ),
                };
                opts.insert(key, value);
            }
            None if name.is_none() => name = Some(arg),
            None => return Err(format!("unexpected argument {arg}").into()),
        }
    }
    let allowed: &[&str] = match command.as_str() {
        "serve" => &["listen", "data-dir", "books-dir"],
        _ => &["data-dir"],
    };
    if let Some(key) = opts.keys().find(|key| !allowed.contains(&key.as_str())) {
        return Err(format!("unknown option --{key}\n\n{USAGE}").into());
    }
    let opt = |key: &str, var: &str| opts.get(key).cloned().or_else(|| env::var(var).ok());
    let data_dir =
        PathBuf::from(opt("data-dir", "QUIRE_DATA_DIR").unwrap_or_else(|| "/var/lib/quire".into()));

    match (command.as_str(), name) {
        ("serve", None) => {
            let books_dir = opt("books-dir", "QUIRE_BOOKS_DIR")
                .map_or_else(|| data_dir.join("books"), PathBuf::from);
            // Creating an existing folder is a no-op, so a read-only books folder is fine.
            fs::create_dir_all(&books_dir)?;
            let listen = opt("listen", "QUIRE_LISTEN").unwrap_or_else(|| "127.0.0.1:8080".into());
            let app = http::App::new(
                db::open(&data_dir)?,
                books_dir,
                jiff::tz::TimeZone::system(),
            );
            tokio::runtime::Runtime::new()?.block_on(http::serve(&listen, app))?;
        }
        ("add-user", Some(name)) => {
            let name = name.trim();
            if name.is_empty() {
                return Err("the name is empty".into());
            }
            let hash = read_password(&mut input)?;
            if auth::create_user(&db::open(&data_dir)?, name, &hash, admin)?.is_none() {
                return Err(format!("{name} is taken").into());
            }
        }
        ("set-password", Some(name)) => {
            let hash = read_password(&mut input)?;
            let mut conn = db::open(&data_dir)?;
            let (user, _) = auth::find(&conn, &name)?.ok_or(format!("no user named {name}"))?;
            auth::set_password(&mut conn, user.id, &hash, None)?;
        }
        _ => return Err(format!("unknown command\n\n{USAGE}").into()),
    }
    Ok(())
}

/// Reads a password line and returns its hash.
fn read_password(input: &mut impl BufRead) -> Result<String, Error> {
    let mut password = String::new();
    input.read_line(&mut password)?;
    let password = password.trim_end_matches(['\r', '\n']);
    if password.is_empty() {
        return Err("the password is empty".into());
    }
    auth::hash_password(password)
}
