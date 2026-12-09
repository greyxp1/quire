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
    sync::Mutex,
};

const USAGE: &str = "\
Usage:
  quire-server serve [--listen ADDR] [--data-dir DIR] [--books-dir DIR] [--join-code CODE | --join-code-file FILE]
  quire-server join-code [--data-dir DIR] [--join-code CODE | --join-code-file FILE]
  quire-server users [--data-dir DIR]
  quire-server set-password NAME [--data-dir DIR]
  quire-server make-admin NAME [--data-dir DIR]

Options fall back to QUIRE_LISTEN, QUIRE_DATA_DIR, QUIRE_BOOKS_DIR, QUIRE_JOIN_CODE and
QUIRE_JOIN_CODE_FILE, then to 127.0.0.1:8080, /var/lib/quire and the books and join-code files in
the data directory. A missing join-code file is created with a new passcode, which people enter
once to join. set-password reads the password from standard input, creates NAME if needed and
signs NAME out everywhere.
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
    let allowed: &[&str] = match command.as_str() {
        "serve" => &[
            "listen",
            "data-dir",
            "books-dir",
            "join-code",
            "join-code-file",
        ],
        "join-code" => &["data-dir", "join-code", "join-code-file"],
        _ => &["data-dir"],
    };
    if let Some(key) = opts.keys().find(|key| !allowed.contains(&key.as_str())) {
        return Err(format!("unknown option --{key}\n\n{USAGE}").into());
    }
    let opt = |key: &str, var: &str| opts.get(key).cloned().or_else(|| env::var(var).ok());
    let data_dir =
        PathBuf::from(opt("data-dir", "QUIRE_DATA_DIR").unwrap_or_else(|| "/var/lib/quire".into()));
    let join_code = || -> Result<String, Error> {
        match opt("join-code", "QUIRE_JOIN_CODE") {
            Some(code) if code.trim().is_empty() => Err("the join code is empty".into()),
            Some(code) => Ok(code.trim().to_owned()),
            None => auth::join_code(
                &opt("join-code-file", "QUIRE_JOIN_CODE_FILE")
                    .map_or_else(|| data_dir.join("join-code"), PathBuf::from),
            ),
        }
    };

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
                join_code: join_code()?,
            });
            tokio::runtime::Runtime::new()?.block_on(http::serve(&listen, app))?;
        }
        ("join-code", None) => println!("{}", join_code()?),
        ("users", None) => {
            for account in auth::accounts(&db::open(&data_dir)?)? {
                let user = account.user;
                println!(
                    "{}{}",
                    user.name,
                    if user.is_admin { " (admin)" } else { "" }
                );
            }
        }
        ("set-password", Some(name)) => {
            let mut password = String::new();
            io::stdin().lock().read_line(&mut password)?;
            let password = password.trim_end_matches(['\r', '\n']);
            if password.is_empty() {
                return Err("the password is empty".into());
            }
            let hash = auth::hash_password(password)?;
            let mut conn = db::open(&data_dir)?;
            match auth::find(&conn, &name)? {
                Some((user, _)) => {
                    auth::set_password(&mut conn, user.id, &hash)?;
                }
                None => {
                    auth::create_user(&conn, &name, &hash)?;
                }
            }
        }
        ("make-admin", Some(name)) => {
            if !auth::make_admin(&db::open(&data_dir)?, &name)? {
                return Err(format!("no user named {name}").into());
            }
        }
        _ => return Err(format!("unknown command\n\n{USAGE}").into()),
    }
    Ok(())
}
