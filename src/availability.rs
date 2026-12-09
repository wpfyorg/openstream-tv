//! Ordinary JioTV discovery evidence, never playback authorization. Store no response bodies,
//! provider credentials or media URLs. A missing observation is not a denied channel.
use crate::{store::Store, television::Channel};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

pub(crate) fn valid_id(s: &str) -> bool {
    !s.is_empty() && s.len() <= 12 && s.bytes().all(|c| c.is_ascii_digit())
}

#[derive(Default)]
pub(crate) struct Visibility {
    pub listed: HashSet<String>,
    pub refused: HashSet<String>,
}
impl Visibility {
    pub fn retain(&self, channels: &mut Vec<Channel>) {
        let positives = channels
            .iter()
            .any(|c| self.listed.contains(&c.id) && !self.refused.contains(&c.id));
        channels.retain(|c| {
            !self.refused.contains(&c.id) && (!positives || self.listed.contains(&c.id))
        });
    }
}

#[derive(Serialize, Deserialize)]
struct Observation {
    issued: bool,
    at: u64,
}
impl Observation {
    fn fresh(&self, t: u64) -> bool {
        self.at <= t && t - self.at < if self.issued { 86400 } else { 900 }
    }
}

pub(crate) struct Evidence;
impl Evidence {
    fn read(store: &Store, scope: &str, t: u64) -> HashMap<String, Observation> {
        if scope.is_empty() {
            return HashMap::new();
        }
        let mut map: HashMap<String, Observation> = store
            .get_opt(&format!("tvAvailability_{scope}"))
            .filter(|v| v.len() <= 256 * 1024)
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        map.retain(|id, v| valid_id(id) && v.fresh(t));
        map
    }
    pub fn apply(store: &Store, scope: &str, t: u64, view: &mut Visibility) {
        for (id, v) in Self::read(store, scope, t) {
            if v.issued {
                view.listed.insert(id);
            } else {
                view.refused.insert(id);
            }
        }
    }
    pub fn record(store: &Store, scope: &str, id: &str, issued: bool, t: u64) {
        if scope.is_empty() || !valid_id(id) {
            return;
        }
        // A frequent MPD reload must not rewrite the persistent store on every request.
        let mut m = Self::read(store, scope, t);
        if m.get(id)
            .is_some_and(|v| v.issued == issued && t - v.at < 300)
        {
            return;
        }
        if m.len() >= 2048 && !m.contains_key(id) {
            if let Some(old) = m.iter().min_by_key(|(_, v)| v.at).map(|(k, _)| k.clone()) {
                m.remove(&old);
            }
        }
        m.insert(id.into(), Observation { issued, at: t });
        if let Ok(json) = serde_json::to_string(&m) {
            let _ = store.set(&format!("tvAvailability_{scope}"), &json);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn rows() -> Vec<Channel> {
        ["1", "2", "3"]
            .into_iter()
            .map(|id| Channel {
                id: id.into(),
                ..Default::default()
            })
            .collect()
    }
    #[test]
    fn saved_outcomes_are_account_scoped_and_expire() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path().to_str().unwrap()).unwrap();
        Evidence::record(&store, "account-a", "1", true, 1000);
        Evidence::record(&store, "account-a", "2", false, 1000);
        for (who, t, n) in [
            ("account-a", 1100, 1),
            ("account-b", 1100, 3),
            ("account-a", 88000, 3),
        ] {
            let mut v = Visibility::default();
            Evidence::apply(&store, who, t, &mut v);
            let mut c = rows();
            v.retain(&mut c);
            assert_eq!(c.len(), n);
        }
    }
    #[test]
    fn no_current_positive_matches_keeps_unknowns_but_not_refusals() {
        let mut v = Visibility::default();
        v.listed.insert("999".into());
        v.refused.insert("2".into());
        let mut c = rows();
        v.retain(&mut c);
        assert_eq!(
            c.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(),
            ["1", "3"]
        );
    }
}
