#!/bin/sh
# Real browser/server regression for provider-login import outcomes. It uses two throwaway
# OpenStream TV servers with synthetic stores, a same-origin proxy, and headless Chrome. It never
# touches a real provider, credential, device, or the user's OpenStream data directory.
#
# Modes:
#   success    the server returns 2xx and the UI clears the form
#   committed  the proxy returns the provider import and logout durability warnings
#   drop       the proxy lets the server commit, then drops the response (outcome unknown)
#   navigated  Settings remounts during an import; the committed warning survives
#   retry      a new preview or file clears the previous import refusal
#
# Requires cargo-built target/debug/ost, node, python3, and Google Chrome. Override with OST_BIN,
# CHROME, and KEEP=1 to keep the temporary directory for inspection.
set -eu

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
OST_BIN=${OST_BIN:-"$ROOT_DIR/target/debug/ost"}
CHROME=${CHROME:-"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"}
PASS=provider-transfer-browser-synthetic

[ -x "$OST_BIN" ] || (cd "$ROOT_DIR" && cargo build)
[ -x "$CHROME" ] || {
  echo "Chrome not found at $CHROME (set CHROME=...)" >&2
  exit 2
}

TMP=$(mktemp -d "${TMPDIR:-/tmp}/openstream-transfer-browser.XXXXXX")
PIDS=""
cleanup() {
  status=$?
  for pid in $PIDS; do kill "$pid" 2>/dev/null || true; done
  # Chrome may still be writing its disposable profile after receiving SIGTERM.
  for pid in $PIDS; do wait "$pid" 2>/dev/null || true; done
  if [ "${KEEP:-0}" = "1" ] || [ "$status" -ne 0 ]; then
    echo "browser regression artifacts: $TMP" >&2
  else
    rm -rf "$TMP"
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

freeport() {
  python3 - <<'PY'
import socket
s = socket.socket()
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()
PY
}

# A loopback port with nothing bound to it. Pointing the servers' outbound proxy variables here
# makes any provider request (plan summary, channel catalogue) fail immediately instead of
# reaching the internet, while NO_PROXY keeps their own loopback traffic direct.
DEAD_PROXY="http://127.0.0.1:$(freeport)"

write_store() {
  python3 - "$1" "$2" <<'PY'
import json
import sys

kind = sys.argv[2]
if kind == "source":
    data = {
        "access_key": "browser-source-key",
        "deviceId": "browser-source-device",
        "extras_device": json.dumps({
            "androidId": "browser-source-plus-device",
            "model": "AFTKA",
            "manufacturer": "Amazon",
            "osVersion": "9",
        }),
        "extras_credentials": json.dumps({
            "number": "919000000000",
            "ssoToken": "synthetic-browser-plus-sso",
            "subscriberId": "synthetic-browser-plus-sub",
            "unique": "synthetic-browser-plus-unique",
            "userId": "synthetic-browser-plus-user",
            "authToken": "synthetic-browser-plus-auth",
            "refreshToken": "synthetic-browser-plus-refresh",
        }),
        "ssoToken": "synthetic-browser-sso",
        "crm": "1000000001",
        "uniqueId": "synthetic-browser-unique",
        "accessToken": "synthetic-browser-access",
        "refreshToken": "synthetic-browser-refresh",
        "lastTokenRefreshTime": "0",
        "lastSSOTokenRefreshTime": "0",
        "active_provider": "jiotv_plus",
    }
else:
    data = {
        "access_key": "browser-dest-key",
        "session_secret": "browser-dest-secret",
        "deviceId": "browser-dest-device",
        "extras_device": json.dumps({
            "androidId": "browser-dest-plus-device",
            "model": "AFTKA",
            "manufacturer": "Amazon",
            "osVersion": "9",
        }),
        "active_provider": "jiotv",
        "custom_marker": "browser-keep",
        "epg_enabled": "false",
    }
open(sys.argv[1], "w").write(
    "[data]\n" + "".join(f"{key} = {json.dumps(value)}\n" for key, value in data.items())
)
PY
}

wait_for() {
  url=$1
  i=0
  while [ "$i" -lt 120 ]; do
    if curl -fsS --max-time 1 "$url" >/dev/null 2>&1; then return 0; fi
    i=$((i + 1))
    sleep 0.15
  done
  echo "timed out waiting for $url" >&2
  return 1
}

start_ost() {
  dir=$1
  port=$2
  # EPG off for both servers: cache preparation needs the provider catalogue, and with the
  # synthetic logins loaded that would be an upstream call. The destination fixture also stores
  # epg_enabled=false; this makes the source server independent of the caller's environment.
  # Any remaining provider or update traffic is routed to the closed local proxy port.
  HTTPS_PROXY="$DEAD_PROXY" https_proxy="$DEAD_PROXY" \
    HTTP_PROXY="$DEAD_PROXY" http_proxy="$DEAD_PROXY" \
    ALL_PROXY="$DEAD_PROXY" all_proxy="$DEAD_PROXY" \
    NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost \
    OPENSTREAM_PATH_PREFIX="$dir" OPENSTREAM_TVPLUS=true OPENSTREAM_EPG=false \
    "$OST_BIN" --skip-update-check serve --host 127.0.0.1 --port "$port" >"$dir/server.log" 2>&1 &
  PIDS="$PIDS $!"
  wait_for "http://127.0.0.1:$port/api/auth/state"
  key_value=$(OPENSTREAM_PATH_PREFIX="$dir" "$OST_BIN" --skip-update-check key show 2>/dev/null |
    sed -n 's|^/k/\([^/]*\)/.*|\1|p' | head -1)
  if [ -z "$key_value" ]; then
    echo "cannot read playlist key for $dir" >&2
    return 1
  fi
  curl -fsS -o /dev/null -H 'Content-Type: application/json' \
    -d "{\"password\":\"$PASS\"}" "http://127.0.0.1:$port/k/$key_value/api/auth/setup"
}

assert_destination() {
  python3 - "$1" "$2" <<'PY'
import json
import sys
import tomllib

data = tomllib.load(open(sys.argv[1], "rb"))["data"]
assert data.get("accessToken") == "synthetic-browser-access"
if sys.argv[2] == "committed":
    assert "extras_credentials" not in data  # The browser also performed a committed logout.
else:
    assert json.loads(data["extras_credentials"])["authToken"] == "synthetic-browser-plus-auth"
assert data.get("access_key") == "browser-dest-key"
assert data.get("deviceId") == "browser-dest-device"
assert data.get("active_provider") == "jiotv"
assert data.get("custom_marker") == "browser-keep"
PY
}

SRC="$TMP/source"
mkdir -p "$SRC"
write_store "$SRC/store_v4.toml" source
SP=$(freeport)
start_ost "$SRC" "$SP"
echo "source server: http://127.0.0.1:$SP"

CP=$(freeport)
"$CHROME" --headless=new --disable-gpu --no-first-run --no-default-browser-check \
  --disable-background-networking --disable-component-update --proxy-server="$DEAD_PROXY" \
  --remote-debugging-port="$CP" --remote-allow-origins='*' \
  --user-data-dir="$TMP/chrome-profile" about:blank >"$TMP/chrome.log" 2>&1 &
PIDS="$PIDS $!"
wait_for "http://127.0.0.1:$CP/json/version"

for MODE in success committed drop navigated retry; do
  DST="$TMP/$MODE"
  mkdir -p "$DST"
  write_store "$DST/store_v4.toml" destination
  DP=$(freeport)
  PP=$(freeport)
  start_ost "$DST" "$DP"

  TARGET_PORT=$DP PROXY_PORT=$PP MODE=$MODE \
    node "$ROOT_DIR/scripts/tests/provider-transfer-browser-proxy.mjs" >"$DST/proxy.log" 2>&1 &
  PIDS="$PIDS $!"
  wait_for "http://127.0.0.1:$PP/api/auth/state"

  echo "== $MODE"
  SRC_PORT=$SP DST_PORT=$PP CDP_PORT=$CP ROOT=$DST PASS=$PASS MODE=$MODE \
    node "$ROOT_DIR/scripts/tests/provider-transfer-browser-drive.mjs"
  assert_destination "$DST/store_v4.toml" "$MODE"
  echo "== $MODE ok"
done
