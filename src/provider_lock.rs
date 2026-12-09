//! A process-wide lock for provider credential transitions. Login, logout, refresh and login
//! import all take this lock around their store commit and the matching in-memory adoption, so a
//! transfer import cannot republish an older store snapshot after a concurrent writer.
//!
//! Provider network requests must not run while this lock is held. Waiting on an upstream token
//! renewal used to keep a login import (and ordinary provider requests) blocked for the full
//! request timeout; callers now perform the network work first, then take this lock to compare the
//! session they refreshed against the live one and commit only if it is unchanged.

use std::sync::{Arc, OnceLock};
use tokio::sync::{Mutex, OwnedMutexGuard};

static LOCK: OnceLock<Arc<Mutex<()>>> = OnceLock::new();

fn shared() -> &'static Arc<Mutex<()>> {
    LOCK.get_or_init(|| Arc::new(Mutex::new(())))
}

/// Acquires an owned guard so it can be moved into a `spawn_blocking` closure and keep protecting
/// the transition even if the request future is cancelled.
pub async fn acquire() -> OwnedMutexGuard<()> {
    shared().clone().lock_owned().await
}
