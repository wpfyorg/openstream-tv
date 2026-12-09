// Store only the presentation preference. Entitlement decisions belong to the
// server and must never be persisted alongside a browser's filter settings.
const key = "jiotv.channelVisibility.v1";
export function channelVisibility(storage) {
  let view = "available";
  try { if (storage()?.getItem(key) === "all") view = "all"; } catch {}
  return {
    get: () => view,
    set(value) {
      view = value === "all" ? "all" : "available";
      try { storage()?.setItem(key, view); } catch {}
    },
    path: () => view === "all" ? "/api/channels?availability=all" : "/api/channels",
  };
}
