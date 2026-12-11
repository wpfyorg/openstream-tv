// Test-only proxy for the provider-login import regression. It forwards the browser's same-origin
// requests to a real OpenStream TV server and can simulate an explicit committed-but-not-durable
// response or a connection loss after the server committed.
import http from "node:http";

const targetPort = Number(process.env.TARGET_PORT);
const proxyPort = Number(process.env.PROXY_PORT);
const mode = process.env.MODE || "pass";
let importRefusalsLeft = mode === "retry" ? 2 : 0;

const server = http.createServer((req, res) => {
  const isImport = req.url?.includes("/api/provider-login-transfer/import");
  const isExtrasLogout = req.method === "POST" && req.url === "/api/extras/logout";
  if (isImport && importRefusalsLeft > 0) {
    importRefusalsLeft--;
    req.resume();
    req.on("end", () => {
      res.writeHead(409, { "content-type": "application/json", "cache-control": "no-store" });
      res.end(JSON.stringify({ message: "Synthetic import refusal." }));
    });
    return;
  }
  const upstream = http.request(
    {
      host: "127.0.0.1",
      port: targetPort,
      path: req.url,
      method: req.method,
      headers: req.headers,
    },
    (up) => {
      if (isImport && mode === "drop") {
        up.resume();
        up.on("end", () => {
          req.socket.destroy();
        });
        return;
      }
      const injectDurability = (isImport && (mode === "committed" || mode === "navigated")) ||
        (isExtrasLogout && mode === "committed");
      if (injectDurability && up.statusCode >= 200 && up.statusCode < 300) {
        up.resume();
        up.on("end", () => {
          const body = JSON.stringify({
            message: isExtrasLogout
              ? "synthetic: JioTV+ logout could not be made durable"
              : "synthetic: provider session saved but not made durable",
            code: "not_durable",
            committed: true,
          });
          res.writeHead(500, {
            "content-type": "application/json",
            "cache-control": "no-store",
            "content-length": Buffer.byteLength(body),
          });
          res.end(body);
        });
        return;
      }
      res.writeHead(up.statusCode || 502, up.headers);
      up.pipe(res);
    },
  );
  upstream.on("error", () => {
    if (!res.headersSent) res.writeHead(502, { "content-type": "text/plain" });
    res.end("upstream error");
  });
  req.pipe(upstream);
});

server.listen(proxyPort, "127.0.0.1", () => {
  console.log(`proxy ${mode} ${proxyPort}->${targetPort}`);
});
