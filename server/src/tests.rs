use std::{
    fs::{self, File},
    io::Write,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    sync::atomic::{AtomicUsize, Ordering},
    time::{Duration, SystemTime},
};

use axum::{
    Router,
    body::{Bytes, to_bytes},
    http::{HeaderMap, Method, Request, StatusCode, header},
};
use jiff::{Timestamp, tz::TimeZone};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tower::ServiceExt;
use zip::{ZipWriter, write::SimpleFileOptions};

use crate::{auth, books, db, http};

struct Test {
    dir: PathBuf,
    app: http::App,
    router: Router,
}

impl Test {
    fn new() -> Self {
        static N: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "quire-server-test-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let books_dir = dir.join("books");
        fs::create_dir_all(&books_dir).unwrap();
        let app = http::App::new(
            db::open(&dir.join("data")).unwrap(),
            books_dir,
            TimeZone::UTC,
        );
        Self {
            dir,
            router: http::router(app.clone()),
            app,
        }
    }

    /// Adds `name` unless they exist.
    fn add(&self, name: &str, password: &str, admin: bool) {
        let hash = auth::hash_password(password).unwrap();
        auth::create_user(&books::lock(&self.app.db), name, &hash, admin).unwrap();
    }

    /// Signs in as `name` with the password `name`, adding them if needed, and returns the token.
    async fn session(&self, name: &str) -> String {
        self.add(name, name, false);
        self.sign_in(name, name).await["token"]
            .as_str()
            .unwrap()
            .to_owned()
    }

    async fn sign_in(&self, name: &str, password: &str) -> Value {
        let body = json!({ "name": name, "password": password });
        let (status, _, bytes) = self
            .send(Method::POST, "/auth/login", None, &[], Some(body))
            .await;
        assert_eq!(
            status,
            StatusCode::OK,
            "{}",
            String::from_utf8_lossy(&bytes)
        );
        serde_json::from_slice(&bytes).unwrap()
    }

    async fn status(
        &self,
        method: Method,
        uri: &str,
        token: Option<&str>,
        body: Option<Value>,
    ) -> StatusCode {
        self.send(method, uri, token, &[], body).await.0
    }

    fn book(&self, rel_path: &str) -> PathBuf {
        let path = self.app.books_dir.join(rel_path);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        path
    }

    async fn send(
        &self,
        method: Method,
        uri: &str,
        token: Option<&str>,
        headers: &[(header::HeaderName, &str)],
        body: Option<Value>,
    ) -> (StatusCode, HeaderMap, Bytes) {
        let mut req = Request::builder().method(method).uri(uri);
        if let Some(token) = token {
            req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
        }
        for (name, value) in headers {
            req = req.header(name, *value);
        }
        let req = match body {
            Some(body) => req
                .header(header::CONTENT_TYPE, "application/json")
                .body(body.to_string().into()),
            None => req.body(axum::body::Body::empty()),
        };
        let res = self.router.clone().oneshot(req.unwrap()).await.unwrap();
        let (parts, body) = res.into_parts();
        (
            parts.status,
            parts.headers,
            to_bytes(body, usize::MAX).await.unwrap(),
        )
    }

    async fn get(&self, uri: &str, token: &str) -> (StatusCode, HeaderMap, Bytes) {
        self.send(Method::GET, uri, Some(token), &[], None).await
    }

    async fn json(&self, method: Method, uri: &str, token: &str, body: Option<Value>) -> Value {
        let (status, _, bytes) = self.send(method, uri, Some(token), &[], body).await;
        assert_eq!(
            status,
            StatusCode::OK,
            "{uri}: {}",
            String::from_utf8_lossy(&bytes)
        );
        serde_json::from_slice(&bytes).unwrap()
    }
}

impl Drop for Test {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

fn write_epub(path: &Path, title: &str, cover: &[u8]) {
    let mut zip = ZipWriter::new(File::create(path).unwrap());
    let mut add = |name: &str, bytes: &[u8]| {
        zip.start_file(name, SimpleFileOptions::default()).unwrap();
        zip.write_all(bytes).unwrap();
    };
    add("mimetype", b"application/epub+zip");
    add(
        "META-INF/container.xml",
        br#"<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#,
    );
    add(
        "OEBPS/content.opf",
        format!(
            r#"<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>{title}</dc:title><dc:creator>Ann &amp; Bo&#233;</dc:creator><meta name="cover" content="art"/></metadata><manifest><item id="text" href="text.xhtml" media-type="application/xhtml+xml"/><item id="art" href="images/cover%20art.png" media-type="image/png"/></manifest><spine><itemref idref="text"/></spine></package>"#
        )
        .as_bytes(),
    );
    add("OEBPS/text.xhtml", b"<html/>");
    add("OEBPS/images/cover art.png", cover);
    zip.finish().unwrap();
}

fn sha(bytes: &[u8]) -> String {
    db::hex(&Sha256::digest(bytes))
}

fn ms(at: &str) -> i64 {
    at.parse::<Timestamp>().unwrap().as_millisecond()
}

fn day(started: &str, ended: &str, active_ms: i64, reading_ms: i64, words: i64) -> Value {
    json!({ "startedAt": ms(started), "endedAt": ms(ended), "activeMs": active_ms, "readingMs": reading_ms, "wordsRead": words, "startChapter": 0, "endChapter": 1 })
}

#[tokio::test]
async fn requires_a_valid_session() {
    let t = Test::new();
    let token = t.session("alice").await;
    for path in [
        "/me",
        "/books",
        "/books/x/file",
        "/books/x/cover",
        "/books/x/state",
        "/books/x/stats",
        "/admin/users",
    ] {
        assert_eq!(
            t.status(Method::GET, path, None, None).await,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            t.status(Method::GET, path, Some("nope"), None).await,
            StatusCode::UNAUTHORIZED
        );
    }
    let (status, _, _) = t
        .send(
            Method::GET,
            "/me",
            None,
            &[(header::AUTHORIZATION, &format!("Basic {token}"))],
            None,
        )
        .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(
        t.json(Method::GET, "/me", &token, None).await,
        json!({ "id": 1, "name": "alice", "isAdmin": false })
    );
}

#[tokio::test]
async fn signs_in_on_several_devices() {
    let t = Test::new();
    t.add("Alice", "secret", false);
    for (name, password) in [("alice", "wrong"), ("nobody", "secret")] {
        assert_eq!(
            t.status(
                Method::POST,
                "/auth/login",
                None,
                Some(json!({ "name": name, "password": password }))
            )
            .await,
            StatusCode::UNAUTHORIZED
        );
    }
    let alice = t.sign_in(" ALICE ", "secret").await;
    assert_eq!(alice["name"], "Alice");
    assert_eq!(alice["isAdmin"], false);
    let phone = alice["token"].as_str().unwrap();
    let tablet = t.sign_in("alice", "secret").await;
    let tablet = tablet["token"].as_str().unwrap();
    assert_ne!(phone, tablet);
    for token in [phone, tablet] {
        assert_eq!(t.json(Method::GET, "/me", token, None).await["id"], 1);
    }
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/register",
            Some(phone),
            Some(json!({ "name": "bob", "password": "pw" }))
        )
        .await,
        StatusCode::NOT_FOUND
    );

    assert_eq!(
        t.status(Method::POST, "/auth/logout", Some(phone), None)
            .await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        t.status(Method::GET, "/me", Some(phone), None).await,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        t.json(Method::GET, "/me", tablet, None).await["name"],
        "Alice"
    );
}

#[tokio::test]
async fn changes_passwords() {
    let t = Test::new();
    let phone = t.session("alice").await;
    let tablet = t.session("alice").await;
    let change =
        |current: &str, new: &str| Some(json!({ "currentPassword": current, "newPassword": new }));
    assert_eq!(
        t.status(Method::POST, "/auth/password", None, change("alice", "new"))
            .await,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/password",
            Some(&phone),
            change("wrong", "new")
        )
        .await,
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/password",
            Some(&phone),
            change("alice", "")
        )
        .await,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/password",
            Some(&phone),
            change("alice", "new")
        )
        .await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(t.json(Method::GET, "/me", &phone, None).await["id"], 1);
    assert_eq!(
        t.status(Method::GET, "/me", Some(&tablet), None).await,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/login",
            None,
            Some(json!({ "name": "alice", "password": "alice" }))
        )
        .await,
        StatusCode::UNAUTHORIZED
    );
    t.sign_in("alice", "new").await;
}

#[tokio::test]
async fn admins_manage_users() {
    let t = Test::new();
    t.add("admin", "admin", true);
    let admin = t.session("admin").await;
    let bob = t.session("bob").await;
    let bob_tablet = t.session("bob").await;

    let add = |name: &str, password: &str| Some(json!({ "name": name, "password": password }));
    for (method, uri, body) in [
        (Method::GET, "/admin/users", None),
        (Method::POST, "/admin/users", add("carol", "carol")),
        (Method::DELETE, "/admin/users/3", None),
        (
            Method::POST,
            "/admin/users/3/reset-password",
            Some(json!({ "password": "x" })),
        ),
    ] {
        assert_eq!(
            t.status(method, uri, Some(&bob), body).await,
            StatusCode::FORBIDDEN
        );
    }
    for (name, password, status) in [
        ("  ", "pw", StatusCode::BAD_REQUEST),
        ("carol", "", StatusCode::BAD_REQUEST),
        ("BOB", "pw", StatusCode::CONFLICT),
    ] {
        assert_eq!(
            t.status(
                Method::POST,
                "/admin/users",
                Some(&admin),
                add(name, password)
            )
            .await,
            status
        );
    }
    let (status, _, bytes) = t
        .send(
            Method::POST,
            "/admin/users",
            Some(&admin),
            &[],
            add(" carol ", "carol"),
        )
        .await;
    assert_eq!(status, StatusCode::CREATED);
    let carol: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(
        (&carol["id"], &carol["name"], &carol["isAdmin"]),
        (&json!(3), &json!("carol"), &json!(false))
    );
    assert!(carol["createdAt"].as_i64().unwrap() > 0);
    let carol = t.session("carol").await;

    let users = t.json(Method::GET, "/admin/users", &admin, None).await["users"].clone();
    assert_eq!(
        users
            .as_array()
            .unwrap()
            .iter()
            .map(|u| (u["id"].clone(), u["name"].clone(), u["isAdmin"].clone()))
            .collect::<Vec<_>>(),
        [
            (json!(1), json!("admin"), json!(true)),
            (json!(2), json!("bob"), json!(false)),
            (json!(3), json!("carol"), json!(false)),
        ]
    );
    assert!(users[0]["createdAt"].as_i64().unwrap() > 0);

    assert_eq!(
        t.status(
            Method::POST,
            "/admin/users/2/reset-password",
            Some(&admin),
            Some(json!({ "password": "fresh" }))
        )
        .await,
        StatusCode::NO_CONTENT
    );
    for token in [&bob, &bob_tablet] {
        assert_eq!(
            t.status(Method::GET, "/me", Some(token), None).await,
            StatusCode::UNAUTHORIZED
        );
    }
    assert_eq!(
        t.status(
            Method::POST,
            "/auth/login",
            None,
            Some(json!({ "name": "bob", "password": "bob" }))
        )
        .await,
        StatusCode::UNAUTHORIZED
    );
    t.sign_in("bob", "fresh").await;

    assert_eq!(
        t.status(Method::DELETE, "/admin/users/1", Some(&admin), None)
            .await,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        t.status(Method::DELETE, "/admin/users/9", Some(&admin), None)
            .await,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        t.status(Method::DELETE, "/admin/users/3", Some(&admin), None)
            .await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        t.status(Method::GET, "/me", Some(&carol), None).await,
        StatusCode::UNAUTHORIZED
    );
    // The name is free again.
    assert_eq!(
        t.status(
            Method::POST,
            "/admin/users",
            Some(&admin),
            add("carol", "pw")
        )
        .await,
        StatusCode::CREATED
    );
}

#[test]
fn adds_users_from_the_command_line() {
    let t = Test::new();
    let dir = t.dir.join("cli");
    let data_dir = ["--data-dir", dir.to_str().unwrap()];
    let run = |args: &[&str], input: &str| {
        let args = args.iter().chain(&data_dir).map(|a| a.to_string());
        crate::run(args, input.as_bytes())
    };
    run(&["add-user", "alice", "--admin"], "pw\n").unwrap();
    run(&["add-user", "bob"], "pw\n").unwrap();
    assert!(run(&["add-user", "Bob"], "pw\n").is_err());
    assert!(run(&["add-user", "carol"], "\n").is_err());
    assert!(run(&["set-password", "dave"], "pw\n").is_err());
    run(&["set-password", "bob"], "new\n").unwrap();
    let conn = db::open(&dir).unwrap();
    let (alice, hash) = auth::find(&conn, "alice").unwrap().unwrap();
    assert!(alice.is_admin && auth::verify_password("pw", &hash));
    let (bob, hash) = auth::find(&conn, "bob").unwrap().unwrap();
    assert!(!bob.is_admin && auth::verify_password("new", &hash));
    assert!(auth::find(&conn, "carol").unwrap().is_none());
}

#[tokio::test]
async fn scans_books_and_rehashes_edits() {
    let t = Test::new();
    let token = t.session("alice").await;
    let path = t.book("shelf/a.epub");
    write_epub(&path, "First", b"cover one");
    write_epub(&t.book(".quire/hidden.epub"), "Hidden", b"x");
    fs::write(t.book("notes.txt"), "not a book").unwrap();

    let books = t.json(Method::GET, "/books", &token, None).await["books"].clone();
    let id = books::book_id("shelf/a.epub");
    let book = &books.as_array().unwrap()[..];
    assert_eq!(book.len(), 1);
    let first = book[0].clone();
    assert_eq!(first["id"], id);
    assert_eq!(first["filename"], "a.epub");
    assert_eq!(first["title"], "First");
    assert_eq!(first["author"], "Ann & Boé");
    assert_eq!(first["epubHash"], sha(&fs::read(&path).unwrap()));
    assert_eq!(first["coverHash"], sha(b"cover one"));
    assert_eq!(first["stateUpdatedAt"], Value::Null);

    let (status, headers, body) = t.get(&format!("/books/{id}/cover"), &token).await;
    assert_eq!((status, &body[..]), (StatusCode::OK, &b"cover one"[..]));
    assert_eq!(headers[header::CONTENT_TYPE], "image/png");

    let (status, headers, body) = t.get(&format!("/books/{id}/file"), &token).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, fs::read(&path).unwrap());
    assert_eq!(headers[header::CONTENT_LENGTH], body.len().to_string());

    // Unchanged files keep their cached metadata.
    books::lock(&t.app.db)
        .execute("UPDATE books SET title = 'cached'", [])
        .unwrap();
    assert_eq!(
        t.json(Method::GET, "/books", &token, None).await["books"][0]["title"],
        "cached"
    );

    write_epub(&path, "Second", b"cover two");
    File::options()
        .write(true)
        .open(&path)
        .unwrap()
        .set_modified(SystemTime::now() + Duration::from_secs(5))
        .unwrap();
    let second = t.json(Method::GET, "/books", &token, None).await["books"][0].clone();
    assert_eq!(second["id"], id);
    assert_eq!(second["title"], "Second");
    assert_eq!(second["coverHash"], sha(b"cover two"));
    assert_ne!(second["epubHash"], first["epubHash"]);
    assert_ne!(second["updatedAt"], first["updatedAt"]);

    // Downloads notice edits made since the last listing.
    write_epub(&path, "Third, which is longer", b"cover three");
    File::options()
        .write(true)
        .open(&path)
        .unwrap()
        .set_modified(SystemTime::now() + Duration::from_secs(10))
        .unwrap();
    let (status, headers, body) = t.get(&format!("/books/{id}/file"), &token).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, fs::read(&path).unwrap());
    assert_eq!(headers[header::CONTENT_LENGTH], body.len().to_string());
    let (_, _, body) = t.get(&format!("/books/{id}/cover"), &token).await;
    assert_eq!(&body[..], b"cover three");

    fs::remove_file(&path).unwrap();
    assert_eq!(
        t.get(&format!("/books/{id}/file"), &token).await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        t.json(Method::GET, "/books", &token, None).await["books"],
        json!([])
    );
}

#[tokio::test]
async fn keeps_moved_books_and_unreadable_folders() {
    let t = Test::new();
    let token = t.session("alice").await;
    write_epub(&t.book("a.epub"), "A", b"a");
    write_epub(&t.book("locked/c.epub"), "C", b"c");
    t.json(Method::GET, "/books", &token, None).await;
    let id = books::book_id("a.epub");
    let position = json!({ "chapterIndex": 2, "blockIndex": 0, "offset": 0, "progress": 0.5, "updatedAt": 10 });
    t.json(
        Method::PUT,
        &format!("/books/{id}/state"),
        &token,
        Some(json!({ "version": 1, "position": position })),
    )
    .await;

    fs::rename(t.book("a.epub"), t.book("shelf/b.epub")).unwrap();
    let locked = t.app.books_dir.join("locked");
    fs::set_permissions(&locked, fs::Permissions::from_mode(0o000)).unwrap();
    let books = t.json(Method::GET, "/books", &token, None).await["books"].clone();
    fs::set_permissions(&locked, fs::Permissions::from_mode(0o755)).unwrap();
    let names: Vec<_> = books
        .as_array()
        .unwrap()
        .iter()
        .map(|b| (b["id"].clone(), b["filename"].clone()))
        .collect();
    assert_eq!(
        names,
        [
            (json!(books::book_id("locked/c.epub")), json!("c.epub")),
            (json!(id), json!("b.epub")),
        ]
    );
    let state = t
        .json(Method::GET, &format!("/books/{id}/state"), &token, None)
        .await;
    assert_eq!(state["position"], position);
    let (status, _, body) = t
        .send(
            Method::GET,
            &format!("/books/{id}/file"),
            Some(&token),
            &[],
            None,
        )
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, fs::read(t.book("shelf/b.epub")).unwrap());

    // A different book taking the old path gets its own id.
    write_epub(&t.book("a.epub"), "New", b"n");
    let books = t.json(Method::GET, "/books", &token, None).await["books"].clone();
    let new = books
        .as_array()
        .unwrap()
        .iter()
        .find(|b| b["filename"] == "a.epub")
        .unwrap();
    assert_eq!(new["title"], "New");
    assert_ne!(new["id"], json!(id));
    assert_eq!(books.as_array().unwrap().len(), 3);
}

#[tokio::test]
async fn merges_state_idempotently() {
    let t = Test::new();
    let token = t.session("alice").await;
    write_epub(&t.book("a.epub"), "A", b"c");
    t.json(Method::GET, "/books", &token, None).await;
    let uri = format!("/books/{}/state", books::book_id("a.epub"));

    assert_eq!(
        t.json(Method::GET, &uri, &token, None).await,
        json!({ "version": 1, "position": null, "days": [], "updatedAt": null })
    );
    let position = json!({ "chapterIndex": 3, "blockIndex": 7, "offset": 12, "progress": 0.25, "updatedAt": 200, "chapterHref": "OEBPS/c3.xhtml" });
    let state = json!({
        "version": 1,
        "position": position,
        "days": [
            day("2026-12-01T20:00:00Z", "2026-12-01T21:00:00Z", 1000, 800, 100),
            // Before 6 AM still counts toward the evening before.
            day("2026-12-02T03:00:00Z", "2026-12-02T04:00:00Z", 500, 400, 50),
            day("2026-12-02T09:00:00Z", "2026-12-02T10:00:00Z", 300, 200, 20),
        ],
    });
    let merged = t.json(Method::PUT, &uri, &token, Some(state.clone())).await;
    assert_eq!(merged["position"], position);
    assert_eq!(
        merged["days"],
        json!([
            day(
                "2026-12-01T20:00:00Z",
                "2026-12-02T04:00:00Z",
                1500,
                1200,
                150
            ),
            day("2026-12-02T09:00:00Z", "2026-12-02T10:00:00Z", 300, 200, 20),
        ])
    );
    assert_eq!(t.json(Method::PUT, &uri, &token, Some(state)).await, merged);
    assert_eq!(t.json(Method::GET, &uri, &token, None).await, merged);
    let stamp = merged["updatedAt"].as_i64().unwrap();
    let books = t.json(Method::GET, "/books", &token, None).await;
    assert_eq!(books["books"][0]["stateUpdatedAt"], stamp);
    let bob = t.session("bob").await;
    let books = t.json(Method::GET, "/books", &bob, None).await;
    assert_eq!(books["books"][0]["stateUpdatedAt"], Value::Null);

    // An older position loses, and each day keeps its largest counts.
    let other = json!({
        "version": 1,
        "position": { "chapterIndex": 1, "blockIndex": 0, "offset": 0, "progress": 0.1, "updatedAt": 100 },
        "days": [day("2026-12-02T09:30:00Z", "2026-12-02T11:00:00Z", 900, 100, 10)],
    });
    let merged = t.json(Method::PUT, &uri, &token, Some(other.clone())).await;
    assert_eq!(merged["position"], position);
    assert!(merged["updatedAt"].as_i64().unwrap() > stamp);
    assert_eq!(
        merged["days"][1],
        day("2026-12-02T09:00:00Z", "2026-12-02T11:00:00Z", 900, 200, 20)
    );
    assert_eq!(t.json(Method::PUT, &uri, &token, Some(other)).await, merged);

    let newer = json!({ "version": 1, "position": { "chapterIndex": 4, "blockIndex": 0, "offset": 0, "progress": 0.3, "updatedAt": 300 } });
    assert_eq!(
        t.json(Method::PUT, &uri, &token, Some(newer)).await["position"]["chapterIndex"],
        4
    );

    let (status, _, _) = t
        .send(
            Method::PUT,
            &uri,
            Some(&token),
            &[],
            Some(json!({ "version": 2, "days": [] })),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, _, _) = t
        .send(
            Method::PUT,
            "/books/missing/state",
            Some(&token),
            &[],
            Some(json!({ "version": 1 })),
        )
        .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn compares_readers() {
    let t = Test::new();
    let alice = t.session("alice").await;
    let bob = t.session("bob").await;
    t.session("carol").await;
    write_epub(&t.book("a.epub"), "A", b"c");
    t.json(Method::GET, "/books", &alice, None).await;
    let id = books::book_id("a.epub");

    let alice_state = json!({
        "version": 1,
        "position": { "chapterIndex": 5, "blockIndex": 0, "offset": 0, "progress": 0.5, "updatedAt": ms("2026-12-03T12:00:00Z") },
        "days": [day("2026-12-03T10:00:00Z", "2026-12-03T11:00:00Z", 700_000, 600_000, 2500)],
    });
    t.json(
        Method::PUT,
        &format!("/books/{id}/state"),
        &alice,
        Some(alice_state),
    )
    .await;
    let bob_state = json!({
        "version": 1,
        "days": [
            day("2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z", 400_000, 300_000, 1500),
            // 5000 wpm is skimming, so it stays out of the speed but counts toward the totals.
            day("2026-12-02T10:00:00Z", "2026-12-02T11:00:00Z", 80_000, 60_000, 5000),
        ],
    });
    t.json(
        Method::PUT,
        &format!("/books/{id}/state"),
        &bob,
        Some(bob_state),
    )
    .await;

    let stats = t
        .json(Method::GET, &format!("/books/{id}/stats"), &bob, None)
        .await;
    assert_eq!(
        stats,
        json!({ "users": [
            { "userId": 1, "name": "alice", "chapterIndex": 5, "progress": 0.5, "totalActiveMs": 700_000, "totalWords": 2500, "wpm": 250.0, "lastReadAt": ms("2026-12-03T12:00:00Z") },
            { "userId": 2, "name": "bob", "chapterIndex": null, "progress": null, "totalActiveMs": 480_000, "totalWords": 6500, "wpm": 300.0, "lastReadAt": ms("2026-12-02T11:00:00Z") },
        ] })
    );
}
