import test from "node:test";
import assert from "node:assert/strict";
import {
  MAX_PASSPHRASE_BYTES,
  MIN_PASSPHRASE_CHARS,
  TransferGeneration,
  TransferUnknownError,
  bytesToBase64,
  passphraseProblem,
  transferAllowed,
  transferImportOutcome,
  transferProviderLabel,
  transferResponseError,
  transferTransportProblem,
} from "./transfer.js";

test("a short or numeric passphrase is refused", () => {
  assert.match(passphraseProblem("short"), /at least/);
  assert.match(passphraseProblem("1234567890123456"), /only digits/);
  assert.equal(passphraseProblem("correct horse battery staple"), "");
  assert.equal(passphraseProblem("x".repeat(MIN_PASSPHRASE_CHARS)), "");
});

test("exactly six ASCII digits are accepted as a leading-zero PIN", () => {
  assert.equal(passphraseProblem("000000"), "");
  assert.equal(passphraseProblem("000123"), "");
  assert.equal(passphraseProblem("999999"), "");
  for (const invalid of [
    "12345",
    "1234567",
    " 123456",
    "123456 ",
    "123456\n",
    "+12345",
    "-12345",
    "１２３４５６",
  ]) {
    assert.notEqual(passphraseProblem(invalid), "", invalid);
  }
});

test("passphrase limits use Unicode scalars and UTF-8 bytes", () => {
  assert.equal(passphraseProblem("😀".repeat(12)), "");
  assert.match(passphraseProblem("😀".repeat(6)), /at least/);
  assert.equal(passphraseProblem("a".repeat(MAX_PASSPHRASE_BYTES)), "");
  assert.match(passphraseProblem("a".repeat(MAX_PASSPHRASE_BYTES + 1)), /UTF-8 bytes/);
  assert.match(passphraseProblem("\u00A0".repeat(12)), /whitespace/);
});

test("bytes are base64 encoded without a stack overflow", () => {
  const bytes = new Uint8Array(256 * 1024);
  for (let index = 0; index < bytes.length; index += 1) bytes[index] = index & 0xff;
  const encoded = bytesToBase64(bytes);
  assert.equal(encoded.length, Math.ceil(bytes.length / 3) * 4);
  assert.equal(Buffer.from(encoded, "base64").equals(Buffer.from(bytes)), true);
});

test("provider labels are stable", () => {
  assert.equal(transferProviderLabel("jiotv"), "JioTV");
  assert.equal(transferProviderLabel("jiotv_plus"), "JioTV+");
  assert.equal(transferProviderLabel("unknown"), "unknown");
});

test("transfer auth gate fails closed unless an admin session is confirmed", () => {
  assert.equal(transferAllowed(null), false);
  assert.equal(transferAllowed({ authenticated: true, passwordSet: true }), true);
  assert.equal(
    transferAllowed({ authenticated: true, passwordSet: true, keyPresented: true }),
    false,
  );
  assert.equal(
    transferAllowed({ authenticated: true, passwordSet: true, authDisabled: true }),
    false,
  );
  assert.equal(transferAllowed({ authenticated: false, passwordSet: true }), false);
});

test("transfer transport requires HTTPS or exact local-loopback HTTP", () => {
  assert.equal(transferTransportProblem({ protocol: "https:", hostname: "tv.example.com" }, true), "");
  assert.equal(transferTransportProblem({ protocol: "http:", hostname: "localhost" }, true), "");
  assert.equal(transferTransportProblem({ protocol: "http:", hostname: "127.0.0.1" }, true), "");
  assert.equal(transferTransportProblem({ protocol: "http:", hostname: "[::1]" }, true), "");
  assert.match(
    transferTransportProblem({ protocol: "http:", hostname: "tv.example.com" }, true),
    /HTTPS|localhost/,
  );
  assert.match(
    transferTransportProblem({ protocol: "http:", hostname: "localhost" }, false),
    /HTTPS|localhost/,
  );
  assert.match(
    transferTransportProblem({ protocol: "http:", hostname: "192.168.1.10" }, true),
    /HTTPS|localhost/,
  );
});

test("import outcome trusts only the server's structured commit flag", () => {
  assert.equal(transferImportOutcome(null), "success");
  assert.equal(transferImportOutcome(new TransferUnknownError("lost")), "unknown");
  assert.equal(
    transferImportOutcome(transferResponseError(500, '{"message":"saved","committed":true}')),
    "committed",
  );
  assert.equal(
    transferImportOutcome(transferResponseError(409, '{"message":"exists"}')),
    "failed",
  );
  assert.equal(transferImportOutcome(new Error("network")), "failed");
  assert.equal(transferImportOutcome(transferResponseError(504, "Gateway Timeout")), "unknown");
  assert.equal(
    transferImportOutcome(transferResponseError(503, '{"code":"destination-unavailable"}')),
    "failed",
  );
});

test("a superseded preview generation is stale and the newer one is current", () => {
  const generation = new TransferGeneration();
  const a = generation.begin();
  assert.equal(generation.isCurrent(a), true);
  const b = generation.begin();
  assert.equal(generation.isCurrent(a), false);
  assert.equal(generation.isCurrent(b), true);
  generation.invalidate();
  assert.equal(generation.isCurrent(b), false);
});
