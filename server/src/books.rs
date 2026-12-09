use std::{
    collections::{HashMap, HashSet},
    fs::{self, File},
    io::{self, Read},
    path::Path,
    sync::Mutex,
    time::UNIX_EPOCH,
};

use quick_xml::{
    Reader, XmlVersion,
    escape::resolve_predefined_entity,
    events::{BytesStart, Event},
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};
use zip::ZipArchive;

use crate::{Error, db::hex};

pub struct Cover {
    pub bytes: Vec<u8>,
    pub mime: String,
    pub hash: String,
}

pub struct Book {
    pub id: String,
    pub rel_path: String,
    pub size: i64,
    pub mtime_ms: i64,
    pub epub_hash: String,
    pub title: Option<String>,
    pub author: Option<String>,
    pub cover: Option<Cover>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    id: String,
    filename: String,
    title: Option<String>,
    author: Option<String>,
    size: i64,
    epub_hash: String,
    cover_hash: Option<String>,
    updated_at: i64,
}

struct Found {
    rel_path: String,
    size: i64,
    mtime_ms: i64,
}

/// The id follows the path, so replacing a book in place keeps its id and reading state.
pub fn book_id(rel_path: &str) -> String {
    hex(&Sha256::digest(rel_path.as_bytes())[..16])
}

/// Indexes new and changed EPUBs under `root` and forgets removed ones. Hashing runs without
/// holding the database so requests keep being served during a large import.
pub fn scan(db: &Mutex<Connection>, root: &Path) -> Result<(), Error> {
    let mut found = Vec::new();
    walk(root, root, &mut found)?;
    let cached: HashMap<String, (i64, i64)> = lock(db)
        .prepare("SELECT rel_path, size, mtime_ms FROM books")?
        .query_map([], |row| Ok((row.get(0)?, (row.get(1)?, row.get(2)?))))?
        .collect::<Result<_, _>>()?;
    let fresh: Vec<Book> = found
        .iter()
        .filter(|f| cached.get(&f.rel_path) != Some(&(f.size, f.mtime_ms)))
        .filter_map(|f| {
            index(root, f)
                .inspect_err(|e| eprintln!("skipping {}: {e}", f.rel_path))
                .ok()
        })
        .collect();
    let present: HashSet<&str> = found.iter().map(|f| f.rel_path.as_str()).collect();
    let mut conn = lock(db);
    let tx = conn.transaction()?;
    for book in &fresh {
        upsert(&tx, book)?;
    }
    for rel_path in cached.keys().filter(|p| !present.contains(p.as_str())) {
        tx.execute("DELETE FROM books WHERE rel_path = ?1", [rel_path])?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list(conn: &Connection) -> rusqlite::Result<Vec<Entry>> {
    conn.prepare("SELECT id, rel_path, title, author, size, epub_hash, cover_hash, mtime_ms FROM books ORDER BY rel_path")?
        .query_map([], |row| {
            let rel_path: String = row.get(1)?;
            Ok(Entry {
                id: row.get(0)?,
                filename: rel_path.rsplit('/').next().unwrap_or_default().to_owned(),
                title: row.get(2)?,
                author: row.get(3)?,
                size: row.get(4)?,
                epub_hash: row.get(5)?,
                cover_hash: row.get(6)?,
                updated_at: row.get(7)?,
            })
        })?
        .collect()
}

pub fn exists(conn: &Connection, id: &str) -> rusqlite::Result<bool> {
    conn.query_row("SELECT 1 FROM books WHERE id = ?1", [id], |_| Ok(()))
        .optional()
        .map(|r| r.is_some())
}

/// The book as it is on disk now, reindexing it if it changed since the last scan.
pub fn current(db: &Mutex<Connection>, root: &Path, id: &str) -> Result<Option<Book>, Error> {
    let Some(book) = lock(db)
        .query_row(
            "SELECT id, rel_path, size, mtime_ms, epub_hash, title, author, cover, cover_mime, cover_hash FROM books WHERE id = ?1",
            [id],
            |row| {
                let cover = match (row.get::<_, Option<Vec<u8>>>(7)?, row.get(8)?, row.get(9)?) {
                    (Some(bytes), Some(mime), Some(hash)) => Some(Cover { bytes, mime, hash }),
                    _ => None,
                };
                Ok(Book {
                    id: row.get(0)?,
                    rel_path: row.get(1)?,
                    size: row.get(2)?,
                    mtime_ms: row.get(3)?,
                    epub_hash: row.get(4)?,
                    title: row.get(5)?,
                    author: row.get(6)?,
                    cover,
                })
            },
        )
        .optional()?
    else {
        return Ok(None);
    };
    let found = match fs::metadata(root.join(&book.rel_path)) {
        Ok(meta) => Found {
            size: meta.len() as i64,
            mtime_ms: mtime_ms(&meta)?,
            rel_path: book.rel_path.clone(),
        },
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            lock(db).execute("DELETE FROM books WHERE id = ?1", [id])?;
            return Ok(None);
        }
        Err(e) => return Err(e.into()),
    };
    if (found.size, found.mtime_ms) == (book.size, book.mtime_ms) {
        return Ok(Some(book));
    }
    let book = index(root, &found)?;
    upsert(&lock(db), &book)?;
    Ok(Some(book))
}

pub fn lock(db: &Mutex<Connection>) -> std::sync::MutexGuard<'_, Connection> {
    db.lock().unwrap_or_else(|e| e.into_inner())
}

fn upsert(conn: &Connection, b: &Book) -> rusqlite::Result<usize> {
    let cover = b.cover.as_ref();
    conn.execute(
        "INSERT OR REPLACE INTO books (id, rel_path, size, mtime_ms, epub_hash, title, author, cover, cover_mime, cover_hash)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
        params![
            b.id,
            b.rel_path,
            b.size,
            b.mtime_ms,
            b.epub_hash,
            b.title,
            b.author,
            cover.map(|c| &c.bytes),
            cover.map(|c| &c.mime),
            cover.map(|c| &c.hash),
        ],
    )
}

/// Skips hidden folders such as `.quire` and `.stfolder`, and never follows folder symlinks.
fn walk(root: &Path, dir: &Path, out: &mut Vec<Found>) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let file_name = entry.file_name();
        let Some(name) = file_name.to_str() else {
            continue;
        };
        if name.starts_with('.') {
            continue;
        }
        let path = entry.path();
        if entry.file_type()?.is_dir() {
            walk(root, &path, out)?;
        } else if name.to_lowercase().ends_with(".epub")
            && let Ok(meta) = fs::metadata(&path)
            && meta.is_file()
            && let Some(rel_path) = path.strip_prefix(root).ok().and_then(Path::to_str)
        {
            out.push(Found {
                rel_path: rel_path.to_owned(),
                size: meta.len() as i64,
                mtime_ms: mtime_ms(&meta)?,
            });
        }
    }
    Ok(())
}

fn mtime_ms(meta: &fs::Metadata) -> io::Result<i64> {
    Ok(meta
        .modified()?
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as i64))
}

/// Keeps the size and time seen before hashing, so a file changing meanwhile is indexed again.
fn index(root: &Path, found: &Found) -> Result<Book, Error> {
    let path = root.join(&found.rel_path);
    let mut file = File::open(&path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0; 1 << 16];
    loop {
        match file.read(&mut buf)? {
            0 => break,
            n => hasher.update(&buf[..n]),
        }
    }
    let meta = read_package(file)
        .inspect_err(|e| eprintln!("no metadata in {}: {e}", found.rel_path))
        .unwrap_or_default();
    Ok(Book {
        id: book_id(&found.rel_path),
        rel_path: found.rel_path.clone(),
        size: found.size,
        mtime_ms: found.mtime_ms,
        epub_hash: hex(&hasher.finalize()),
        title: meta.title,
        author: meta.author,
        cover: meta.cover,
    })
}

#[derive(Default)]
struct Package {
    title: Option<String>,
    author: Option<String>,
    cover: Option<Cover>,
}

struct Item {
    id: String,
    href: String,
    mime: String,
    properties: String,
}

/// Reads the title, author and cover the way the app does, from the container and OPF only.
fn read_package(file: File) -> Result<Package, Error> {
    let mut zip = ZipArchive::new(file)?;
    let opf_path = entry(&mut zip, "META-INF/container.xml")
        .and_then(|xml| {
            let mut reader = Reader::from_reader(&xml[..]);
            loop {
                match reader.read_event().ok()? {
                    Event::Start(e) | Event::Empty(e) if e.local_name().as_ref() == "rootfile" => {
                        return attr(&e, "full-path");
                    }
                    Event::Eof => return None,
                    _ => {}
                }
            }
        })
        .or_else(|| {
            zip.file_names()
                .flatten()
                .find(|n| n.to_lowercase().ends_with(".opf"))
                .map(|n| n.into_owned())
        })
        .ok_or("no package document")?;
    let opf = entry(&mut zip, &opf_path).ok_or("missing package document")?;

    let mut package = Package::default();
    let mut cover_id = None;
    let mut items = Vec::new();
    let mut reader = Reader::from_reader(&opf[..]);
    let mut text: Option<(bool, String)> = None;
    loop {
        match reader.read_event()? {
            Event::Start(e) if text.is_none() => match e.local_name().as_ref() {
                "title" if package.title.is_none() => text = Some((true, String::new())),
                "creator" if package.author.is_none() => text = Some((false, String::new())),
                _ => opf_tag(&e, &opf_path, &mut cover_id, &mut items),
            },
            Event::Empty(e) => opf_tag(&e, &opf_path, &mut cover_id, &mut items),
            Event::Text(t) => {
                if let Some((_, s)) = &mut text {
                    s.push_str(&t.xml10_content());
                }
            }
            Event::CData(t) => {
                if let Some((_, s)) = &mut text {
                    s.push_str(&t);
                }
            }
            Event::GeneralRef(r) => {
                if let Some((_, s)) = &mut text {
                    match r.resolve_char_ref()? {
                        Some(c) => s.push(c),
                        None => s.push_str(
                            resolve_predefined_entity(&r.xml10_content()).unwrap_or_default(),
                        ),
                    }
                }
            }
            Event::End(_) => {
                if let Some((is_title, s)) = text.take() {
                    let value = Some(s.trim().to_owned()).filter(|s| !s.is_empty());
                    if is_title {
                        package.title = value
                    } else {
                        package.author = value
                    }
                }
            }
            Event::Eof => break,
            _ => {}
        }
    }

    let images = || items.iter().filter(|i| i.mime.starts_with("image/"));
    let cover = images()
        .find(|i| i.properties.split(' ').any(|p| p == "cover-image"))
        .or_else(|| cover_id.and_then(|id| images().find(|i| i.id == id)))
        .or_else(|| {
            images().find(|i| {
                i.href
                    .rsplit('/')
                    .next()
                    .unwrap_or_default()
                    .to_lowercase()
                    .contains("cover")
            })
        });
    package.cover = cover.and_then(|item| {
        let bytes = entry(&mut zip, &item.href)?;
        Some(Cover {
            hash: hex(&Sha256::digest(&bytes)),
            mime: item.mime.clone(),
            bytes,
        })
    });
    Ok(package)
}

fn opf_tag(e: &BytesStart, opf_path: &str, cover_id: &mut Option<String>, items: &mut Vec<Item>) {
    match e.local_name().as_ref() {
        "meta" if attr(e, "name").as_deref() == Some("cover") => *cover_id = attr(e, "content"),
        "item" => {
            if let (Some(id), Some(href)) = (attr(e, "id"), attr(e, "href")) {
                items.push(Item {
                    id,
                    href: resolve(opf_path, &href),
                    mime: attr(e, "media-type").unwrap_or_default(),
                    properties: attr(e, "properties").unwrap_or_default(),
                });
            }
        }
        _ => {}
    }
}

fn attr(e: &BytesStart, name: &str) -> Option<String> {
    e.attributes()
        .flatten()
        .find(|a| a.key.local_name().as_ref().eq_ignore_ascii_case(name))
        .and_then(|a| {
            a.normalized_value(XmlVersion::default())
                .ok()
                .map(|v| v.into_owned())
        })
}

/// Falls back to a case-insensitive match that sloppy EPUBs need.
fn entry(zip: &mut ZipArchive<File>, path: &str) -> Option<Vec<u8>> {
    let index = zip.index_for_name(path).or_else(|| {
        zip.file_names()
            .position(|n| n.is_ok_and(|n| n.eq_ignore_ascii_case(path)))
    })?;
    let mut file = zip.by_index(index).ok()?;
    let mut bytes = Vec::with_capacity(file.size() as usize);
    file.read_to_end(&mut bytes).ok()?;
    Some(bytes)
}

/// Resolves `href` against the folder of `base`, dropping any fragment and URL encoding.
fn resolve(base: &str, href: &str) -> String {
    let href = href.split('#').next().unwrap_or_default();
    let href = percent_decode(href).unwrap_or_else(|| href.to_owned());
    let joined = match (href.strip_prefix('/'), base.rsplit_once('/')) {
        (Some(absolute), _) => absolute.to_owned(),
        (None, Some((dir, _))) => format!("{dir}/{href}"),
        (None, None) => href,
    };
    let mut parts = Vec::new();
    for part in joined.split('/') {
        match part {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            _ => parts.push(part),
        }
    }
    parts.join("/")
}

fn percent_decode(s: &str) -> Option<String> {
    let mut out = Vec::with_capacity(s.len());
    let mut bytes = s.bytes();
    while let Some(b) = bytes.next() {
        if b == b'%' {
            let hex = [bytes.next()?, bytes.next()?];
            out.push(u8::from_str_radix(std::str::from_utf8(&hex).ok()?, 16).ok()?);
        } else {
            out.push(b);
        }
    }
    String::from_utf8(out).ok()
}
