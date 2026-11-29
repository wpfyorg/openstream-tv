// Decides what the HTTPS onboarding card should show for the current page.
//
// `loc` is a location-like object (origin, protocol, hostname, port). `status`
// is /api/status (its publicOrigin is the configured or tunnel-discovered
// external HTTPS origin) and `tlsInfo` is /tls/status (the certificate the
// running listener serves). Reuse this instead of building URLs from
// location.hostname: behind Cloudflare Tunnel or an HTTPS reverse proxy that
// would append the internal TLS port, which is not reachable externally.
function normalizedHost(name) {
  return (name || "").replace(/^\[|\]$/g, "").toLowerCase();
}

function tryUrl(value) {
  try {
    return new URL(value);
  } catch {
    return null;
  }
}

export function deriveTlsOnboarding(loc, status, tlsInfo) {
  const publicOrigin = status?.publicOrigin || null;
  const publicUrl = publicOrigin ? tryUrl(publicOrigin) : null;
  const tlsPort = tlsInfo?.tlsPort ?? null;
  const loopback = ["localhost", "127.0.0.1", "::1"].includes(normalizedHost(loc.hostname));

  // Exact external origin: the browser is already on the trusted HTTPS URL.
  if (publicUrl && loc.origin === publicUrl.origin) {
    return {
      mode: "external",
      httpsUrl: publicUrl.origin,
      showTrust: false,
      showDownload: false,
      loopback,
    };
  }

  // HTTP access to the configured public host: point at its HTTPS origin
  // rather than the backend TLS port.
  if (
    publicUrl &&
    loc.protocol === "http:" &&
    normalizedHost(loc.hostname) === normalizedHost(publicUrl.hostname)
  ) {
    return {
      mode: "external",
      httpsUrl: publicUrl.origin,
      showTrust: false,
      showDownload: false,
      loopback,
    };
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
      loopback,
    };
  }

  if (!tlsInfo?.tls || !tlsPort) {
    return { mode: "off", httpsUrl: null, showTrust: false, showDownload: false, loopback };
  }

  const url = new URL(loc.origin);
  url.protocol = "https:";
  url.port = String(tlsPort);
  return {
    mode: loopback ? "localhost-http" : "lan-http",
    httpsUrl: url.origin,
    // localhost HTTP is already a secure context; it needs no certificate.
    showTrust: !loopback,
    showDownload: !loopback,
    loopback,
  };
}