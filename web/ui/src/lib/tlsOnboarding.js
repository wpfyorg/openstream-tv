// Decides what the HTTPS onboarding card should show for the current page.
//
// `loc` is a location-like object (origin, protocol, hostname, port). `status`
// is /api/status (its publicOrigin is the configured or tunnel-discovered
// external HTTPS origin) and `tlsInfo` is /tls/status (the certificate the
// running listener serves). Reuse this instead of building URLs from
// location.hostname: behind Cloudflare Tunnel or an HTTPS reverse proxy that
// would append the internal TLS port, which is not reachable externally.
export function deriveTlsOnboarding(loc, status, tlsInfo) {
  const publicOrigin = status?.publicOrigin || null;
  const tlsPort = tlsInfo?.tlsPort ?? null;
  const external = !!publicOrigin && loc.origin === publicOrigin;

  if (external) {
    // The browser is already on the trusted external HTTPS origin. Never send
    // it to the backend TLS port, and never ask it to trust the backend cert.
    return { mode: "external", httpsUrl: loc.origin, showTrust: false, showDownload: false };
  }

  if (loc.protocol === "https:") {
    const port = loc.port || "443";
    const direct = !!tlsPort && String(tlsPort) === port;
    // A direct TLS request keeps its own origin and port. An HTTPS request on
    // any other port is some proxy we do not control: preserve the origin and
    // do not advertise the backend certificate.
    return {
      mode: direct ? "direct-https" : "external-https",
      httpsUrl: loc.origin,
      showTrust: direct,
      showDownload: direct,
    };
  }

  if (!tlsInfo?.tls || !tlsPort) {
    return { mode: "off", httpsUrl: null, showTrust: false, showDownload: false };
  }

  const host = (loc.hostname || "").replace(/^\[|\]$/g, "");
  const loopback = host === "localhost" || host === "127.0.0.1" || host === "::1";
  const url = new URL(loc.origin);
  url.protocol = "https:";
  url.port = String(tlsPort);
  return {
    mode: loopback ? "localhost-http" : "lan-http",
    httpsUrl: url.origin,
    // localhost HTTP is already a secure context; it needs no certificate.
    showTrust: !loopback,
    showDownload: !loopback,
  };
}