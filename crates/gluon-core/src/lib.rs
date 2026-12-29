//! MC-version-agnostic core library for the Gluon optimization mod.

pub mod anvil;
pub mod error;
pub mod handles;
pub mod nbt;
#[cfg(feature = "net")]
pub mod net;
pub mod pools;
pub mod section_store;
pub mod simd_math;

pub use error::{GluonError, Result};
pub use handles::{Handle, HandleTable};
pub use pools::GluonPools;
pub use section_store::{SectionStore, SectionStoreStats};
