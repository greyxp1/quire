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

/// Books read back from the database leave out their cover, which only the cover request needs.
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

/// `state_updated_at` changes whenever the listing user's reading state for the book does, so
/// clients only send and fetch state that changed.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    id: String,
    filename: String,
    folder: Option<String>,
    title: Option<String>,
    author: Option<String>,
    size: i64,
    epub_hash: String,
    cover_hash: Option<String>,
    updated_at: i64,
    state_updated_at: Option<i64>,
}

struct Found {
    rel_path: String,
    size: i64,
    mtime_ms: i64,
}

struct Cached {
    id: String,
    size: i64,
    mtime_ms: i64,
    epub_hash: String,
}

/// A new book's id follows its path, so replacing a book in place keeps its id and reading state.
pub fn book_id(rel_path: &str) -> String {
    hex(&Sha256::digest(rel_path.as_bytes())[..16])
}

/// Indexes new and changed EPUBs under `root` and forgets removed ones. A book moved or renamed
/// keeps its id when its contents are unchanged, and books in folders that cannot be read stay
/// listed. Hashing runs without holding the database so requests keep being served during a large
/// import, while `scanning` keeps concurrent listings from hashing the same files twice.
pub fn scan(db: &Mutex<Connection>, scanning: &Mutex<()>, root: &Path) -> Result<(), Error> {
    let _scanning = scanning.lock().unwrap_or_else(|e| e.into_inner());
    let mut found = Vec::new();
    let mut unreadable = Vec::new();
    walk(root, root, &mut found, &mut unreadable)?;
    let cached: HashMap<String, Cached> = lock(db)
        .prepare("SELECT rel_path, id, size, mtime_ms, epub_hash FROM books")?
        .query_map([], |row| {
            Ok((
                row.get(0)?,
                Cached {
                    id: row.get(1)?,
                    size: row.get(2)?,
                    mtime_ms: row.get(3)?,
                    epub_hash: row.get(4)?,
                },
            ))
        })?
        .collect::<Result<_, _>>()?;
    let mut fresh: Vec<Book> = found
        .iter()
        .filter(|f| {
            cached
                .get(&f.rel_path)
                .is_none_or(|c| (c.size, c.mtime_ms) != (f.size, f.mtime_ms))
        })
        .filter_map(|f| {
            index(root, f)
                .inspect_err(|e| eprintln!("skipping {}: {e}", f.rel_path))
                .ok()
        })
        .collect();
    let present: HashSet<&str> = found.iter().map(|f| f.rel_path.as_str()).collect();
    let gone: Vec<&String> = cached
        .keys()
        .filter(|p| !present.contains(p.as_str()) && !unreadable.iter().any(|d| p.starts_with(d)))
        .collect();
    let mut moved: HashMap<&str, &str> = gone
        .iter()
        .map(|p| (cached[*p].epub_hash.as_str(), cached[*p].id.as_str()))
        .collect();
    let mut taken: HashSet<String> = cached.values().map(|c| c.id.clone()).collect();
    for book in &mut fresh {
        if let Some(c) = cached.get(&book.rel_path) {
            book.id = c.id.clone();
        } else if let Some(id) = moved.remove(book.epub_hash.as_str()) {
            book.id = id.to_owned();
        } else if taken.contains(&book.id) {
            // A book moved away from this path still holds the id the path would give.
            book.id = random_id()?;
        }
        taken.insert(book.id.clone());
    }
    let mut conn = lock(db);
    let tx = conn.transaction()?;
    for book in &fresh {
        upsert(&tx, book)?;
    }
    // Moved books were replaced under their new path, so this only removes deleted ones.
    for rel_path in gone {
        tx.execute("DELETE FROM books WHERE rel_path = ?1", [rel_path])?;
    }
    tx.commit()?;
    Ok(())
}

fn random_id() -> Result<String, Error> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes)?;
    Ok(hex(&bytes))
}

pub fn list(conn: &Connection, user: i64) -> rusqlite::Result<Vec<Entry>> {
    conn.prepare(
        "SELECT b.id, b.rel_path, b.title, b.author, b.size, b.epub_hash, b.cover_hash, b.mtime_ms, s.updated_at
         FROM books b LEFT JOIN states s ON s.book_id = b.id AND s.user_id = ?1
         ORDER BY b.rel_path",
    )?
    .query_map([user], |row| {
        let rel_path: String = row.get(1)?;
        let (folder, filename) = match rel_path.rsplit_once('/') {
            Some((dir, name)) => (Some(dir.to_owned()), name.to_owned()),
            None => (None, rel_path),
        };
        Ok(Entry {
            id: row.get(0)?,
            filename,
            folder,
            title: row.get(2)?,
            author: row.get(3)?,
            size: row.get(4)?,
            epub_hash: row.get(5)?,
            cover_hash: row.get(6)?,
            updated_at: row.get(7)?,
            state_updated_at: row.get(8)?,
        })
    })?
    .collect()
}

pub fn exists(conn: &Connection, id: &str) -> rusqlite::Result<bool> {
    conn.query_row("SELECT 1 FROM books WHERE id = ?1", [id], |_| Ok(()))
        .optional()
        .map(|r| r.is_some())
}

/// The book as it is on disk now, reindexing it if it changed since the last scan. A missing file
/// is left for the next scan, which notices when it moved.
pub fn current(db: &Mutex<Connection>, root: &Path, id: &str) -> Result<Option<Book>, Error> {
    let Some(book) = lock(db)
        .query_row(
            "SELECT id, rel_path, size, mtime_ms, epub_hash, title, author FROM books WHERE id = ?1",
            [id],
            |row| {
                Ok(Book {
                    id: row.get(0)?,
                    rel_path: row.get(1)?,
                    size: row.get(2)?,
                    mtime_ms: row.get(3)?,
                    epub_hash: row.get(4)?,
                    title: row.get(5)?,
                    author: row.get(6)?,
                    cover: None,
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
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    if (found.size, found.mtime_ms) == (book.size, book.mtime_ms) {
        return Ok(Some(book));
    }
    let fresh = Book {
        id: book.id,
        ..index(root, &found)?
    };
    upsert(&lock(db), &fresh)?;
    Ok(Some(fresh))
}

/// The cover's type and bytes.
pub fn cover(conn: &Connection, id: &str) -> rusqlite::Result<Option<(String, Vec<u8>)>> {
    conn.query_row(
        "SELECT cover_mime, cover FROM books WHERE id = ?1 AND cover IS NOT NULL",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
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

/// Skips hidden folders such as `.quire` and `.stfolder`, and never follows folder symlinks. A
/// subfolder that cannot be read is skipped and noted in `unreadable` as its path with a trailing
/// slash.
fn walk(
    root: &Path,
    dir: &Path,
    out: &mut Vec<Found>,
    unreadable: &mut Vec<String>,
) -> io::Result<()> {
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
        let rel_path = path.strip_prefix(root).ok().and_then(Path::to_str);
        if entry.file_type()?.is_dir() {
            if let Err(e) = walk(root, &path, out, unreadable) {
                eprintln!("skipping {}: {e}", path.display());
                unreadable.extend(rel_path.map(|p| format!("{p}/")));
            }
        } else if name.to_lowercase().ends_with(".epub")
            && let Ok(meta) = fs::metadata(&path)
            && meta.is_file()
            && let Ok(mtime_ms) = mtime_ms(&meta)
            && let Some(rel_path) = rel_path
        {
            out.push(Found {
                rel_path: rel_path.to_owned(),
                size: meta.len() as i64,
                mtime_ms,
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
