//! A process-wide lock for provider credential transitions. Login, logout, refresh and login
//! import all take this lock around their store commit and the matching in-memory adoption, so a
//! transfer import cannot republish an older store snapshot after a concurrent writer.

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
