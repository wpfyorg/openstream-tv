import assert from "node:assert/strict";
import test from "node:test";

import { deriveTlsOnboarding } from "./tlsOnboarding.js";

function loc(url) {
  const parsed = new URL(url);
  return {
    origin: parsed.origin,
    protocol: parsed.protocol,
    hostname: parsed.hostname,
    port: parsed.port,
  };
}

const tlsOn = { tls: true, tlsPort: 5443 };
const tlsOff = { tls: false, tlsPort: null };

test("direct LAN HTTP offers the LAN HTTPS endpoint", () => {
  const card = deriveTlsOnboarding(loc("http://192.168.11.1:5001"), {}, tlsOn);
  assert.equal(card.mode, "lan-http");
  assert.equal(card.httpsUrl, "https://192.168.11.1:5443");
  assert.equal(card.showTrust, true);
  assert.equal(card.showDownload, true);
});

test("direct LAN HTTPS preserves its own origin", () => {
  const card = deriveTlsOnboarding(loc("https://192.168.11.1:5443"), {}, tlsOn);
  assert.equal(card.mode, "direct-https");
  assert.equal(card.httpsUrl, "https://192.168.11.1:5443");
  assert.equal(card.showTrust, true);
});

test("localhost HTTP stays usable and needs no certificate", () => {
  const card = deriveTlsOnboarding(loc("http://localhost:5001"), {}, tlsOn);
  assert.equal(card.mode, "localhost-http");
  assert.equal(card.httpsUrl, "https://localhost:5443");
  assert.equal(card.showTrust, false);
  assert.equal(card.showDownload, false);
});

test("external HTTPS never gains the internal TLS port", () => {
  const status = { publicOrigin: "https://tv.example.com" };
  const card = deriveTlsOnboarding(loc("https://tv.example.com"), status, tlsOn);
  assert.equal(card.mode, "external");
  assert.equal(card.httpsUrl, "https://tv.example.com");
  assert.equal(card.showTrust, false);
  assert.equal(card.showDownload, false);
});

test("external HTTPS with a custom public port keeps that port", () => {
  const status = { publicOrigin: "https://tv.example.com:8443" };
  const card = deriveTlsOnboarding(loc("https://tv.example.com:8443"), status, tlsOn);
  assert.equal(card.mode, "external");
  assert.equal(card.httpsUrl, "https://tv.example.com:8443");
  assert.equal(card.showTrust, false);
});

test("reverse proxy on a non-listener port is not substituted", () => {
  const status = { publicOrigin: "https://localhost:8443" };
  const card = deriveTlsOnboarding(loc("https://localhost:8443"), status, {
    tls: true,
    tlsPort: 5544,
  });
  assert.equal(card.mode, "external");
  assert.equal(card.httpsUrl, "https://localhost:8443");
  assert.equal(card.showTrust, false);
});

test("an HTTPS request on another port without a public origin keeps its origin", () => {
  const card = deriveTlsOnboarding(loc("https://localhost:8443"), {}, {
    tls: true,
    tlsPort: 5544,
  });
  assert.equal(card.mode, "external-https");
  assert.equal(card.httpsUrl, "https://localhost:8443");
  assert.equal(card.showTrust, false);
});

test("IPv6 authorities are formatted correctly", () => {
  const card = deriveTlsOnboarding(loc("http://[fe80::1]:5001"), {}, tlsOn);
  assert.equal(card.mode, "lan-http");
  assert.equal(card.httpsUrl, "https://[fe80::1]:5443");
});

test("TLS disabled with external HTTPS shows no local setup", () => {
  const status = { publicOrigin: "https://tv.example.com" };
  const card = deriveTlsOnboarding(loc("https://tv.example.com"), status, tlsOff);
  assert.equal(card.mode, "external");
  assert.equal(card.showTrust, false);
  assert.equal(card.showDownload, false);
});

test("TLS disabled without external termination reports off", () => {
  const card = deriveTlsOnboarding(loc("http://localhost:5001"), {}, tlsOff);
  assert.equal(card.mode, "off");
  assert.equal(card.httpsUrl, null);
});

test("TLS off on localhost keeps the loopback exception", () => {
  const card = deriveTlsOnboarding(loc("http://localhost:5001"), {}, tlsOff);
  assert.equal(card.mode, "off");
  assert.equal(card.loopback, true);
});

test("HTTP access to the configured public host uses its HTTPS origin", () => {
  const status = { publicOrigin: "https://tv.example.com" };
  const card = deriveTlsOnboarding(loc("http://tv.example.com"), status, tlsOn);
  assert.equal(card.mode, "external");
  assert.equal(card.httpsUrl, "https://tv.example.com");
  assert.equal(card.showTrust, false);
  assert.equal(card.showDownload, false);
});

test("HTTP access to a host with a custom public port uses the public origin", () => {
  const status = { publicOrigin: "https://tv.example.com:8443" };
  const card = deriveTlsOnboarding(loc("http://tv.example.com"), status, tlsOn);
  assert.equal(card.httpsUrl, "https://tv.example.com:8443");
});

test("IPv6 public hosts match without bracket confusion", () => {
  const status = { publicOrigin: "https://[2001:db8::1]" };
  const card = deriveTlsOnboarding(loc("http://[2001:db8::1]"), status, tlsOn);
  assert.equal(card.mode, "external");
  assert.equal(card.httpsUrl, "https://[2001:db8::1]");
});