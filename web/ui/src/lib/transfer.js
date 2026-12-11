// Helpers for the admin provider-login transfer card. Kept free of Svelte and DOM so the
// passphrase/PIN policy, auth gate and binary encoding can be unit tested with node:test.

export const MIN_PASSPHRASE_CHARS = 12;
export const MAX_PASSPHRASE_BYTES = 1024;

/** Stable provider ids in the transfer document. */
export const TRANSFER_PROVIDERS = ["jiotv", "jiotv_plus"];

const UNICODE_WHITESPACE = /^\p{White_Space}+$/u;
const SIX_DIGIT_PIN = /^[0-9]{6}$/;

export function transferProviderLabel(id) {
  if (id === "jiotv") return "JioTV";
  if (id === "jiotv_plus") return "JioTV+";
  return String(id);
}

/**
 * Why a passphrase or PIN is not acceptable, or an empty string when it is. The contract is shared
 * with Rust and Kotlin: exactly six ASCII digits, or at least 12 Unicode scalar values, at most
 * 1024 UTF-8 bytes, not only ASCII digits, and not entirely Unicode White_Space. A six-digit PIN is
 * easier to guess offline than a long passphrase.
 */
export function passphraseProblem(value) {
  if (typeof value !== "string") return "Enter a passphrase or PIN.";
  if (value.length === 6 && SIX_DIGIT_PIN.test(value)) return "";
  const scalars = [...value].length;
  if (scalars < MIN_PASSPHRASE_CHARS) {
    return `Use a 6-digit PIN or a passphrase with at least ${MIN_PASSPHRASE_CHARS} characters.`;
  }
  if (new TextEncoder().encode(value).length > MAX_PASSPHRASE_BYTES) {
    return `Use no more than ${MAX_PASSPHRASE_BYTES} UTF-8 bytes.`;
  }
  if (/^[0-9]+$/.test(value)) {
    return "Use a 6-digit PIN or a passphrase that is not only digits.";
  }
  if (UNICODE_WHITESPACE.test(value)) {
    return "Enter a passphrase or PIN, not only whitespace.";
  }
  return "";
}

/** Fail closed unless /api/auth/state positively confirms an admin session. */
export function transferAllowed(authInfo) {
  return Boolean(
    authInfo &&
      authInfo.authenticated === true &&
      authInfo.passwordSet === true &&
      authInfo.authDisabled !== true &&
      authInfo.keyPresented !== true,
  );
}

/** Exact cleartext hosts that a browser treats as a secure local origin. */
const LOOPBACK_HOSTS = new Set(["localhost", "127.0.0.1", "[::1]", "::1"]);

/** A transfer whose response was lost or did not finish; this attempt's outcome is unknown. */
export class TransferUnknownError extends Error {
  constructor(message) {
    super(message);
    this.name = "TransferUnknownError";
    this.unknown = true;
  }
}

/**
 * Parses a non-2xx transfer response. Only the server's explicit `committed: true` marks this
 * attempt as persisted; a later status read is never used as evidence.
 */
export function transferResponseError(status, text, statusText = "") {
  let payload = null;
  try {
    payload = JSON.parse(text);
  } catch {
    // Keep the plain response text.
  }
  const message =
    (typeof payload?.message === "string" && payload.message) ||
    text ||
    statusText ||
    "The transfer request failed.";
  const error = new Error(message);
  error.status = status;
  error.code = payload?.code;
  error.committed = payload?.committed === true;
  return error;
}

/** One of `success`, `committed`, `unknown` or `failed` for an import response/exception. */
export function transferImportOutcome(error) {
  if (!error) return "success";
  if (error.unknown === true) return "unknown";
  if (error.committed === true) return "committed";
  if ([502, 503, 504].includes(error.status) && !error.code) return "unknown";
  return "failed";
}

/**
 * A passphrase must not cross untrusted cleartext HTTP. `window.isSecureContext` alone can be
 * true for a plain-HTTP origin a policy or the user marked trustworthy, so require either real
 * HTTPS or plain HTTP on an exact loopback host as well as the secure-context check.
 */
export function transferTransportProblem(location, isSecureContext) {
  if (!isSecureContext) {
    return "Open this page over HTTPS or from the server's localhost.";
  }
  if (location?.protocol === "https:") return "";
  if (location?.protocol === "http:" && LOOPBACK_HOSTS.has((location.hostname || "").toLowerCase())) {
    return "";
  }
  return "Open this page over HTTPS or from the server's localhost.";
}

/** Base64 for an ArrayBuffer/Uint8Array without spreading a large file onto the call stack. */
export function bytesToBase64(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = "";
  const chunk = 0x8000;
  for (let index = 0; index < view.length; index += chunk) {
    binary += String.fromCharCode(...view.subarray(index, index + chunk));
  }
  return btoa(binary);
}

/**
 * A monotonically increasing token for a preview/file request. Asynchronous metadata is published
 * only while its token is current; choosing another file, clearing the preview, switching mode or
 * leaving the page invalidates older replies deterministically.
 */
export class TransferGeneration {
  #value = 0;

  begin() {
    this.#value += 1;
    return this.#value;
  }

  current() {
    return this.#value;
  }

  invalidate() {
    this.#value += 1;
  }

  isCurrent(token) {
    return token === this.#value;
  }
}
