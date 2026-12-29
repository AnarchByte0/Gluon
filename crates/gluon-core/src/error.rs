//! Error types for `gluon-core`.

use thiserror::Error;

/// Result alias for `gluon-core` operations.
pub type Result<T> = std::result::Result<T, GluonError>;

/// Errors returned by `gluon-core` subsystems.
#[derive(Debug, Error)]
pub enum GluonError {
    /// Underlying filesystem or stream I/O error.
    #[error("i/o error: {0}")]
    Io(#[from] std::io::Error),

    /// Input buffer ended before the expected value was complete.
    #[error("unexpected end of buffer (needed {needed} more bytes)")]
    UnexpectedEof { needed: usize },

    /// A `VarInt` exceeded 5 encoded bytes.
    #[error("VarInt exceeded maximum length of 5 bytes")]
    VarIntTooLong,

    /// A packet frame length was invalid or exceeded limits.
    #[error("invalid packet length {length} (max: {max})")]
    InvalidPacketLength { length: i32, max: usize },

    /// Compression or decompression failure, or zip-bomb limit exceeded.
    #[error("compression error: {0}")]
    Compression(String),

    /// Malformed or overly deep/large NBT payload.
    #[error("nbt error: {0}")]
    Nbt(String),

    /// Malformed Anvil `.mca` / `.mcc` region data or invalid coordinates.
    #[error("anvil error: {0}")]
    Anvil(String),

    /// Cryptographic parameter or key length error.
    #[error("crypto error: {0}")]
    Crypto(String),

    /// A generational handle was invalid, stale, or already freed.
    #[error("invalid or stale handle: 0x{0:016X}")]
    InvalidHandle(u64),

    /// Thread pool creation or execution failure.
    #[error("pool error: {0}")]
    Pool(String),
}
