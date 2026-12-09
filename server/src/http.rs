use std::{ops::Deref, path::PathBuf, sync::Arc, sync::Mutex};

use axum::{
    Extension, Json, Router,
    body::Body,
    extract::{Path, Request, State},
    http::{HeaderMap, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
};
use jiff::tz::TimeZone;
use rusqlite::Connection;
use serde::Deserialize;
use serde_json::json;
use tokio::sync::Semaphore;
use tokio_util::io::ReaderStream;

use crate::{
    auth::{self, User},
    books::{self, lock},
    state,
};

// Each Argon2 hash takes 19 MiB, so a burst of sign ins cannot exhaust memory.
const HASHING: usize = 4;

pub struct Inner {
    pub db: Mutex<Connection>,
    pub books_dir: PathBuf,
    tz: TimeZone,
    scanning: Mutex<()>,
    hashing: Semaphore,
}

#[derive(Clone)]
pub struct App(Arc<Inner>);

impl App {
    pub fn new(db: Connection, books_dir: PathBuf, tz: TimeZone) -> Self {
        Self(Arc::new(Inner {
            db: Mutex::new(db),
            books_dir,
            tz,
            scanning: Mutex::new(()),
            hashing: Semaphore::new(HASHING),
        }))
    }

    /// Runs database, password and file work off the async workers.
    async fn run<T: Send + 'static>(
        &self,
        f: impl FnOnce(&Inner) -> Result<T, ApiError> + Send + 'static,
    ) -> Result<T, ApiError> {
        let app = self.0.clone();
        tokio::task::spawn_blocking(move || f(&app))
            .await
            .map_err(|e| ApiError::Internal(e.to_string()))?
    }

    /// Runs password hashing a few at a time.
    async fn hash<T: Send + 'static>(
        &self,
        f: impl FnOnce(&Inner) -> Result<T, ApiError> + Send + 'static,
    ) -> Result<T, ApiError> {
        let _permit = self.hashing.acquire().await?;
        self.run(f).await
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
    Forbidden(&'static str),
    Conflict(&'static str),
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
            Self::Forbidden(message) => (StatusCode::FORBIDDEN, message).into_response(),
            Self::Conflict(message) => (StatusCode::CONFLICT, message).into_response(),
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
        .route("/auth/logout", post(logout))
        .route("/auth/password", post(change_password))
        .route("/admin/users", get(users).post(add_user))
        .route("/admin/users/{id}", delete(delete_user))
        .route("/admin/users/{id}/reset-password", post(reset_password))
        .route("/books", get(list))
        .route("/books/{id}/cover", get(cover))
        .route("/books/{id}/file", get(file))
        .route("/books/{id}/state", get(get_state).put(put_state))
        .route("/books/{id}/stats", get(stats))
        .layer(middleware::from_fn_with_state(app.clone(), authenticate))
        .route("/auth/login", post(login))
        .with_state(app)
}

pub async fn serve(listen: &str, app: App) -> std::io::Result<()> {
    let listener = tokio::net::TcpListener::bind(listen).await?;
    eprintln!("listening on {}", listener.local_addr()?);
    axum::serve(listener, router(app)).await
}

fn bearer(headers: &HeaderMap) -> Option<String> {
    headers
        .get(header::AUTHORIZATION)?
        .to_str()
        .ok()?
        .strip_prefix("Bearer ")
        .map(str::to_owned)
}

async fn authenticate(
    State(app): State<App>,
    mut req: Request,
    next: Next,
) -> Result<Response, ApiError> {
    let token = bearer(req.headers()).ok_or(ApiError::Unauthorized)?;
    let user = app
        .run(move |app| Ok(auth::authenticate(&lock(&app.db), &token)?))
        .await?
        .ok_or(ApiError::Unauthorized)?;
    req.extensions_mut().insert(user);
    Ok(next.run(req).await)
}

#[derive(Deserialize)]
struct Credentials {
    name: String,
    password: String,
}

#[derive(Deserialize)]
struct NewPassword {
    password: String,
}

fn signed_in(user: User, token: String) -> Json<serde_json::Value> {
    Json(json!({ "id": user.id, "name": user.name, "isAdmin": user.is_admin, "token": token }))
}

fn check_password(password: &str) -> Result<(), ApiError> {
    if password.is_empty() {
        return Err(ApiError::BadRequest("Choose a password".into()));
    }
    Ok(())
}

async fn login(
    State(app): State<App>,
    Json(c): Json<Credentials>,
) -> Result<Json<serde_json::Value>, ApiError> {
    app.hash(move |app| {
        let found = auth::find(&lock(&app.db), c.name.trim())?;
        let Some((user, hash)) = found else {
            return Err(ApiError::Unauthorized);
        };
        // Hashing takes a while, so it runs without holding the database.
        if !auth::verify_password(&c.password, &hash) {
            return Err(ApiError::Unauthorized);
        }
        let token = auth::create_session(&lock(&app.db), user.id)?;
        Ok(signed_in(user, token))
    })
    .await
}

async fn logout(State(app): State<App>, headers: HeaderMap) -> Result<StatusCode, ApiError> {
    let token = bearer(&headers).ok_or(ApiError::Unauthorized)?;
    app.run(move |app| Ok(auth::end_session(&lock(&app.db), &token)?))
        .await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn me(Extension(user): Extension<User>) -> Json<User> {
    Json(user)
}

fn require_admin(user: &User) -> Result<(), ApiError> {
    if !user.is_admin {
        return Err(ApiError::Forbidden("Only admins can manage users"));
    }
    Ok(())
}

async fn users(
    State(app): State<App>,
    Extension(user): Extension<User>,
) -> Result<Response, ApiError> {
    require_admin(&user)?;
    let users = app.run(|app| Ok(auth::accounts(&lock(&app.db))?)).await?;
    Ok(Json(json!({ "users": users })).into_response())
}

async fn delete_user(
    State(app): State<App>,
    Extension(user): Extension<User>,
    Path(id): Path<i64>,
) -> Result<StatusCode, ApiError> {
    require_admin(&user)?;
    if id == user.id {
        return Err(ApiError::BadRequest("You cannot remove yourself".into()));
    }
    if !app
        .run(move |app| Ok(auth::delete_user(&mut lock(&app.db), id)?))
        .await?
    {
        return Err(ApiError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn reset_password(
    State(app): State<App>,
    Extension(user): Extension<User>,
    Path(id): Path<i64>,
    Json(body): Json<NewPassword>,
) -> Result<StatusCode, ApiError> {
    require_admin(&user)?;
    check_password(&body.password)?;
    let found = app
        .hash(move |app| {
            let hash = auth::hash_password(&body.password)?;
            Ok(auth::set_password(&mut lock(&app.db), id, &hash, None)?)
        })
        .await?;
    if !found {
        return Err(ApiError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn add_user(
    State(app): State<App>,
    Extension(user): Extension<User>,
    Json(c): Json<Credentials>,
) -> Result<(StatusCode, Json<auth::Account>), ApiError> {
    require_admin(&user)?;
    let name = c.name.trim().to_owned();
    if name.is_empty() {
        return Err(ApiError::BadRequest("Choose a name".into()));
    }
    check_password(&c.password)?;
    let account = app
        .hash(move |app| {
            let hash = auth::hash_password(&c.password)?;
            auth::create_user(&lock(&app.db), &name, &hash, false)?
                .ok_or(ApiError::Conflict("That name is taken"))
        })
        .await?;
    Ok((StatusCode::CREATED, Json(account)))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PasswordChange {
    current_password: String,
    new_password: String,
}

/// Signs the user out on their other devices, keeping this one signed in.
async fn change_password(
    State(app): State<App>,
    Extension(user): Extension<User>,
    headers: HeaderMap,
    Json(body): Json<PasswordChange>,
) -> Result<StatusCode, ApiError> {
    check_password(&body.new_password)?;
    let token = bearer(&headers).ok_or(ApiError::Unauthorized)?;
    app.hash(move |app| {
        let found = auth::find(&lock(&app.db), &user.name)?;
        // Forbidden rather than Unauthorized, which would read as the session having ended.
        if !found.is_some_and(|(_, hash)| auth::verify_password(&body.current_password, &hash)) {
            return Err(ApiError::Forbidden("Wrong password"));
        }
        let hash = auth::hash_password(&body.new_password)?;
        auth::set_password(&mut lock(&app.db), user.id, &hash, Some(&token))?;
        Ok(())
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn list(
    State(app): State<App>,
    Extension(user): Extension<User>,
) -> Result<Response, ApiError> {
    let books = app
        .run(move |app| {
            books::scan(&app.db, &app.scanning, &app.books_dir)?;
            Ok(books::list(&lock(&app.db), user.id)?)
        })
        .await?;
    Ok(Json(json!({ "books": books })).into_response())
}

async fn cover(State(app): State<App>, Path(id): Path<String>) -> Result<Response, ApiError> {
    let (mime, bytes) = app
        .run(move |app| {
            books::current(&app.db, &app.books_dir, &id)?.ok_or(ApiError::NotFound)?;
            books::cover(&lock(&app.db), &id)?.ok_or(ApiError::NotFound)
        })
        .await?;
    Ok(([(header::CONTENT_TYPE, mime)], bytes).into_response())
}

/// Streams the file so large books never sit in memory. The length comes from the opened file so
/// it matches what is sent even when the file changed since it was indexed.
async fn file(State(app): State<App>, Path(id): Path<String>) -> Result<Response, ApiError> {
    let book = app
        .run(move |app| books::current(&app.db, &app.books_dir, &id)?.ok_or(ApiError::NotFound))
        .await?;
    let file = match tokio::fs::File::open(app.books_dir.join(&book.rel_path)).await {
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Err(ApiError::NotFound),
        file => file?,
    };
    let size = file.metadata().await?.len();
    Ok((
        [
            (header::CONTENT_TYPE, "application/epub+zip".to_owned()),
            (header::CONTENT_LENGTH, size.to_string()),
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
