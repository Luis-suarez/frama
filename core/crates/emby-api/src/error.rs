use thiserror::Error;

#[derive(Debug, Error)]
pub enum ApiError {
    #[error("invalid server url: {0}")]
    InvalidUrl(String),

    #[error("network error: {0}")]
    Network(String),

    #[error("authentication failed (HTTP {status}): {message}")]
    AuthFailed { status: u16, message: String },

    #[error("server returned HTTP {status}: {message}")]
    HttpStatus { status: u16, message: String },

    #[error("failed to parse server response: {0}")]
    Deserialize(String),
}
