mod books;
mod db;
mod http;
mod state;
#[cfg(test)]
mod tests;

use std::{collections::HashMap, env, fs, path::PathBuf, process::ExitCode, sync::Mutex};

const USAGE: &str = "\
Usage:
  quire-server serve [--listen ADDR] [--data-dir DIR] [--books-dir DIR]
  quire-server invite NAME [--data-dir DIR]
  quire-server users [--data-dir DIR]
  quire-server revoke NAME [--data-dir DIR]

Options fall back to QUIRE_LISTEN, QUIRE_DATA_DIR and QUIRE_BOOKS_DIR, then to 127.0.0.1:8080,
/var/lib/quire and the books folder in the data directory. invite prints a new token for NAME,
replacing any earlier one, and revoke disables it while keeping NAME's reading history.
";

type Error = Box<dyn std::error::Error + Send + Sync>;

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("quire-server: {e}");
            ExitCode::FAILURE
        }
    }
}

fn run() -> Result<(), Error> {
    let mut args = env::args().skip(1);
    let command = args.next().unwrap_or_default();
    if matches!(command.as_str(), "help" | "-h" | "--help") {
        print!("{USAGE}");
        return Ok(());
    }
    let mut name = None;
    let mut opts = HashMap::new();
    while let Some(arg) = args.next() {
        match arg.strip_prefix("--") {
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
    let allowed: &[&str] = if command == "serve" {
        &["listen", "data-dir", "books-dir"]
    } else {
        &["data-dir"]
    };
    if let Some(key) = opts.keys().find(|key| !allowed.contains(&key.as_str())) {
        return Err(format!("unknown option --{key}\n\n{USAGE}").into());
    }
    let opt = |key: &str, var: &str| opts.get(key).cloned().or_else(|| env::var(var).ok());
    let data_dir =
        PathBuf::from(opt("data-dir", "QUIRE_DATA_DIR").unwrap_or_else(|| "/var/lib/quire".into()));

    match (command.as_str(), name) {
        ("serve", None) => {
            let books_dir = match opt("books-dir", "QUIRE_BOOKS_DIR") {
                Some(dir) => PathBuf::from(dir),
                None => {
                    let dir = data_dir.join("books");
                    fs::create_dir_all(&dir)?;
                    dir
                }
            };
            let listen = opt("listen", "QUIRE_LISTEN").unwrap_or_else(|| "127.0.0.1:8080".into());
            let app = http::App::new(http::Inner {
                db: Mutex::new(db::open(&data_dir)?),
                books_dir,
                tz: jiff::tz::TimeZone::system(),
            });
            tokio::runtime::Runtime::new()?.block_on(http::serve(&listen, app))?;
        }
        ("invite", Some(name)) => println!("{}", db::invite(&db::open(&data_dir)?, &name)?),
        ("users", None) => {
            for (name, active) in db::users(&db::open(&data_dir)?)? {
                println!("{name}{}", if active { "" } else { " (revoked)" });
            }
        }
        ("revoke", Some(name)) => {
            if !db::revoke(&db::open(&data_dir)?, &name)? {
                return Err(format!("no user named {name}").into());
            }
        }
        _ => return Err(format!("unknown command\n\n{USAGE}").into()),
    }
    Ok(())
}
