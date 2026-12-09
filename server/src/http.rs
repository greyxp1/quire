use std::{ops::Deref, path::PathBuf, sync::Arc, sync::Mutex};

use axum::{
    Extension, Json, Router,
    body::Body,
    extract::{Path, Request, State},
    http::{HeaderMap, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::get,
};
use jiff::tz::TimeZone;
use rusqlite::Connection;
use serde_json::json;
use tokio_util::io::ReaderStream;

use crate::{
    books::{self, lock},
    db::{self, User},
    state,
};

pub struct Inner {
    pub db: Mutex<Connection>,
    pub books_dir: PathBuf,
    pub tz: TimeZone,
}

#[derive(Clone)]
pub struct App(Arc<Inner>);

impl App {
    pub fn new(inner: Inner) -> Self {
        Self(Arc::new(inner))
    }

    /// Runs database and file work off the async workers.
    async fn run<T: Send + 'static>(
        &self,
        f: impl FnOnce(&Inner) -> Result<T, ApiError> + Send + 'static,
    ) -> Result<T, ApiError> {
        let app = self.0.clone();
        tokio::task::spawn_blocking(move || f(&app))
            .await
            .map_err(|e| ApiError::Internal(e.to_string()))?
    }
}

impl Deref for App {
    type Target = Inner;
    fn deref(&self) -> &Inner {
        &self.0
    }
}

#[derive(Debug)]
pub enum ApiError {
    Unauthorized,
    NotFound,
    BadRequest(String),
    Internal(String),
}

impl<E: std::fmt::Display> From<E> for ApiError {
    fn from(e: E) -> Self {
        Self::Internal(e.to_string())
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        match self {
            Self::Unauthorized => (
                StatusCode::UNAUTHORIZED,
                [(header::WWW_AUTHENTICATE, "Bearer")],
            )
                .into_response(),
            Self::NotFound => StatusCode::NOT_FOUND.into_response(),
            Self::BadRequest(message) => (StatusCode::BAD_REQUEST, message).into_response(),
            Self::Internal(message) => {
                eprintln!("{message}");
                StatusCode::INTERNAL_SERVER_ERROR.into_response()
            }
        }
    }
}

pub fn router(app: App) -> Router {
    Router::new()
        .route("/me", get(me))
        .route("/books", get(list))
        .route("/books/{id}/cover", get(cover))
        .route("/books/{id}/file", get(file))
        .route("/books/{id}/state", get(get_state).put(put_state))
        .route("/books/{id}/stats", get(stats))
        .layer(middleware::from_fn_with_state(app.clone(), auth))
        .with_state(app)
}

pub async fn serve(listen: &str, app: App) -> std::io::Result<()> {
    let listener = tokio::net::TcpListener::bind(listen).await?;
    eprintln!("listening on {}", listener.local_addr()?);
    axum::serve(listener, router(app)).await
}

async fn auth(State(app): State<App>, mut req: Request, next: Next) -> Result<Response, ApiError> {
    let token = req
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "))
        .ok_or(ApiError::Unauthorized)?
        .to_owned();
    let user = app
        .run(move |app| Ok(db::authenticate(&lock(&app.db), &token)?))
        .await?
        .ok_or(ApiError::Unauthorized)?;
    req.extensions_mut().insert(user);
    Ok(next.run(req).await)
}

async fn me(Extension(user): Extension<User>) -> Json<User> {
    Json(user)
}

async fn list(State(app): State<App>) -> Result<Response, ApiError> {
    let books = app
        .run(|app| {
            books::scan(&app.db, &app.books_dir)?;
            Ok(books::list(&lock(&app.db))?)
        })
        .await?;
    Ok(Json(json!({ "books": books })).into_response())
}

async fn cover(
    State(app): State<App>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let book = app
        .run(move |app| books::current(&app.db, &app.books_dir, &id)?.ok_or(ApiError::NotFound))
        .await?;
    let cover = book.cover.ok_or(ApiError::NotFound)?;
    if let Some(unchanged) = not_modified(&headers, &cover.hash) {
        return Ok(unchanged);
    }
    Ok((
        [
            (header::CONTENT_TYPE, cover.mime),
            (header::ETAG, etag(&cover.hash)),
        ],
        cover.bytes,
    )
        .into_response())
}

/// Streams the file so large books never sit in memory.
async fn file(
    State(app): State<App>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let book = app
        .run(move |app| books::current(&app.db, &app.books_dir, &id)?.ok_or(ApiError::NotFound))
        .await?;
    if let Some(unchanged) = not_modified(&headers, &book.epub_hash) {
        return Ok(unchanged);
    }
    let file = tokio::fs::File::open(app.books_dir.join(&book.rel_path)).await?;
    Ok((
        [
            (header::CONTENT_TYPE, "application/epub+zip".to_owned()),
            (header::CONTENT_LENGTH, book.size.to_string()),
            (header::ETAG, etag(&book.epub_hash)),
        ],
        Body::from_stream(ReaderStream::new(file)),
    )
        .into_response())
}

async fn get_state(
    State(app): State<App>,
    Extension(user): Extension<User>,
    Path(id): Path<String>,
) -> Result<Json<state::State>, ApiError> {
    app.run(move |app| {
        let conn = lock(&app.db);
        if !books::exists(&conn, &id)? {
            return Err(ApiError::NotFound);
        }
        Ok(Json(state::load(&conn, user.id, &id)?))
    })
    .await
}

async fn put_state(
    State(app): State<App>,
    Extension(user): Extension<User>,
    Path(id): Path<String>,
    Json(incoming): Json<state::State>,
) -> Result<Json<state::State>, ApiError> {
    app.run(move |app| {
        let mut conn = lock(&app.db);
        if !books::exists(&conn, &id)? {
            return Err(ApiError::NotFound);
        }
        Ok(Json(state::merge(
            &mut conn, user.id, &id, incoming, &app.tz,
        )?))
    })
    .await
}

async fn stats(State(app): State<App>, Path(id): Path<String>) -> Result<Response, ApiError> {
    let users = app
        .run(move |app| {
            let conn = lock(&app.db);
            if !books::exists(&conn, &id)? {
                return Err(ApiError::NotFound);
            }
            Ok(state::stats(&conn, &id)?)
        })
        .await?;
    Ok(Json(json!({ "users": users })).into_response())
}

fn etag(hash: &str) -> String {
    format!("\"{hash}\"")
}

fn not_modified(headers: &HeaderMap, hash: &str) -> Option<Response> {
    let tag = etag(hash);
    let matches = headers
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())?
        .split(',')
        .map(str::trim)
        .any(|t| t == "*" || t.trim_start_matches("W/") == tag);
    matches.then(|| (StatusCode::NOT_MODIFIED, [(header::ETAG, tag)]).into_response())
}
