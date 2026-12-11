// Chrome DevTools driver for the provider-login browser regression. Expects the ports and the
// synthetic admin password from provider-transfer-browser-test.sh; never uses real credentials.
import fs from "node:fs/promises";
import path from "node:path";

const srcPort = process.env.SRC_PORT;
const dstPort = process.env.DST_PORT;
const cdpPort = process.env.CDP_PORT;
const root = process.env.ROOT;
const pass = process.env.PASS;
const mode = process.env.MODE || "pass";
const passphrase = "correct horse battery staple regression";
const downloadDir = path.join(root, "downloads");
await fs.rm(downloadDir, { recursive: true, force: true });
await fs.mkdir(downloadDir, { recursive: true });

const targets = await (await fetch(`http://127.0.0.1:${cdpPort}/json/list`)).json();
const target = targets.find((t) => t.type === "page");
if (!target) throw new Error("no page target");
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((resolve, reject) => {
  ws.onopen = resolve;
  ws.onerror = reject;
});
let nextId = 1;
const pending = new Map();
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data);
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject, timer } = pending.get(msg.id);
    pending.delete(msg.id);
    clearTimeout(timer);
    if (msg.error) reject(new Error(JSON.stringify(msg.error)));
    else resolve(msg.result);
  }
};
function send(method, params = {}) {
  const id = nextId++;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Chrome timed out during ${method}`));
    }, 25000);
    pending.set(id, { resolve, reject, timer });
    ws.send(JSON.stringify({ id, method, params }));
  });
}
async function evaluate(expression) {
  const result = await send("Runtime.evaluate", {
    expression,
    awaitPromise: true,
    returnByValue: true,
  });
  if (result.exceptionDetails) throw new Error(result.exceptionDetails.text || "evaluation failed");
  return result.result.value;
}
async function waitFor(expression, timeout = 25000) {
  const started = Date.now();
  while (Date.now() - started < timeout) {
    try {
      if (await evaluate(expression)) return true;
    } catch {}
    await new Promise((r) => setTimeout(r, 200));
  }
  throw new Error(`timeout waiting for ${expression}`);
}
async function waitText(text, timeout = 25000) {
  return waitFor(`document.body && document.body.innerText.includes(${JSON.stringify(text)})`, timeout);
}
async function clickText(text) {
  const ok = await evaluate(`(() => {
    const nodes = [...document.querySelectorAll('button,a')];
    const node = nodes.find((n) => (n.textContent || '').trim().includes(${JSON.stringify(text)}));
    if (!node) return false;
    node.click();
    return true;
  })()`);
  if (!ok) throw new Error(`no clickable text ${text}`);
}
async function fillPlaceholder(placeholder, value) {
  const find = `[...document.querySelectorAll('input')].find((n) => n.placeholder === ${JSON.stringify(placeholder)})`;
  await waitFor(`!!(${find})`);
  const ok = await evaluate(`(() => {
    const el = ${find};
    if (!el) return false;
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    setter.call(el, ${JSON.stringify(value)});
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  if (!ok) throw new Error(`no input placeholder ${placeholder}`);
}
async function setFile(filePath) {
  const doc = await send("DOM.getDocument", { depth: -1, pierce: true });
  const found = await send("DOM.querySelector", {
    nodeId: doc.root.nodeId,
    selector: 'input[type="file"]',
  });
  if (!found.nodeId) throw new Error("no file input");
  await send("DOM.setFileInputFiles", { files: [filePath], nodeId: found.nodeId });
  await evaluate("document.querySelector('input[type=file]')?.dispatchEvent(new Event('change', { bubbles: true }))");
}
async function goto(url) {
  await send("Page.navigate", { url });
  await waitFor(`location.href === ${JSON.stringify(url)} && document.readyState === 'complete'`);
}
async function waitForDownload(timeout = 30000) {
  const started = Date.now();
  while (Date.now() - started < timeout) {
    const names = (await fs.readdir(downloadDir)).filter(
      (n) => n.endsWith(".ostv") && !n.endsWith(".crdownload"),
    );
    if (names.length) {
      const file = path.join(downloadDir, names[0]);
      const st = await fs.stat(file).catch(() => null);
      if (st && st.size > 0) return file;
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error("download did not appear");
}
async function ensureSettings(port) {
  await goto(`http://127.0.0.1:${port}/#/settings`);
  const login = `['Enter the admin password', 'Choose an admin password', 'No admin password is set yet']
    .some((message) => document.body.innerText.includes(message))`;
  await waitFor(`(${login}) || document.body.innerText.includes('Encrypted login file')`);
  if (await evaluate(login)) {
    await fillPlaceholder("Password", pass);
    await clickText("Sign in");
    await waitFor("!document.body.innerText.includes('Enter the admin password')");
  }
  await waitText("Encrypted login file");
  await waitText("Export login");
}

await send("Page.enable");
await send("Runtime.enable");
await send("Network.enable");
await send("Network.setBlockedURLs", {
  urls: ["*jio.com*", "*jiocinema*", "*akamaized*", "*cloudfront*"],
});
try {
  await send("Page.setDownloadBehavior", { behavior: "allow", downloadPath: downloadDir });
} catch {
  await send("Browser.setDownloadBehavior", { behavior: "allow", downloadPath: downloadDir });
}

console.log("source-settings");
await ensureSettings(srcPort);
console.log("source-export");
await clickText("Export login");
await fillPlaceholder("6-digit PIN or passphrase (12+ characters)", passphrase);
await fillPlaceholder("Repeat PIN or passphrase", passphrase);
await clickText("Download encrypted file");
const exported = await waitForDownload();
const magic = (await fs.readFile(exported)).subarray(0, 8).toString("latin1");
if (magic !== "OSTVXFER") throw new Error(`bad export magic ${magic}`);
console.log(`source-export-ok ${magic}`);

console.log("destination-settings");
await ensureSettings(dstPort);
await clickText("Import login");
await waitFor("!!document.querySelector('input[type=file]')");
await setFile(exported);
await waitText("Selected:");
await fillPlaceholder("PIN or passphrase for this file", passphrase);
await clickText("Preview import");
await waitText("Confirm import");
console.log("destination-preview-ok");

if (mode === "navigated") {
  // Pause delivery to the Settings instance, not the server write. The operation must finish
  // after the hash router destroys the form and be visible in the replacement Settings view.
  await evaluate(`(() => {
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, options) => {
      const response = originalFetch(input, options);
      if (input === "/api/provider-login-transfer/import") {
        const resumed = new Promise((resolve) => { window.fixtureResumeImport = resolve; });
        await resumed;
      }
      return response;
    };
  })()`);
}
await clickText("Confirm import");
if (mode === "navigated") {
  await waitFor("typeof window.fixtureResumeImport === 'function'");
  await evaluate("location.hash = '#/channels'");
  await waitFor("!document.body.innerText.includes('Encrypted login file')");
  const canUnload = "window.dispatchEvent(new Event('beforeunload', { cancelable: true }))";
  if (await evaluate(canUnload)) throw new Error("leaving Settings lost the pending import guard");
  await evaluate("window.fixtureResumeImport()");
  await waitFor(canUnload);
  await evaluate("location.hash = '#/settings'");
  await waitText("could not confirm the write was durable");
  if (await evaluate("document.querySelector('input[type=file]') !== null")) {
    throw new Error("returning to Settings restored the abandoned import form");
  }
  console.log("destination-navigated-warning-retained");
}
if (mode === "retry") {
  const selectablePreview = "[...document.querySelectorAll('button')].some((b) => b.textContent.trim() === 'Confirm import' && !b.disabled)";
  const noStaleBanner = "!(document.body.innerText.includes('The server refused the import') || document.body.innerText.includes('Synthetic import refusal.'))";
  await waitText("Synthetic import refusal.");
  await clickText("Preview import");
  await waitFor(selectablePreview);
  if (!(await evaluate(noStaleBanner))) throw new Error("a fresh preview showed an old refusal");
  await clickText("Confirm import");
  await waitText("Synthetic import refusal.");
  await setFile(exported);
  await waitFor("document.body.innerText.includes('Selected:') && !document.body.innerText.includes('Confirm import')");
  if (!(await evaluate(noStaleBanner))) throw new Error("a new file showed an old refusal");
  await fillPlaceholder("PIN or passphrase for this file", passphrase);
  await clickText("Preview import");
  await waitFor(selectablePreview);
  await clickText("Confirm import");
  console.log("destination-old-import-warning-cleared");
}
if (mode === "success" || mode === "retry") {
  await waitText("Provider login imported");
  console.log("destination-success-message");
} else if (mode === "committed" || mode === "navigated") {
  await waitText("could not confirm the write was durable");
  console.log("destination-committed-message");
} else if (mode === "drop") {
  await waitText("result is unknown");
  console.log("destination-unknown-message");
} else {
  throw new Error(`unknown mode ${mode}`);
}

const text = await evaluate("document.body.innerText");
const formRetained = text.includes("Selected:") && text.includes("Confirm import");
if (mode === "drop" && !formRetained) {
  throw new Error("unknown outcome cleared the import form");
}
if (mode !== "drop" && formRetained) {
  throw new Error("successful/committed outcome left the import form armed");
}

const status = await evaluate("fetch('/api/status').then((r) => r.json())");
if (status.jiotv?.loggedIn !== true || status.extras?.connected !== true) {
  throw new Error(`status not connected after ${mode}: ${JSON.stringify(status)}`);
}
console.log(`destination-status-ok mode=${mode}`);
if (mode === "committed") {
  // Count only successful post-logout status reads. The change event starts a second refresh
  // after the immediate refresh; make sure that one has settled before asserting the warning.
  await evaluate(`(() => {
    window.confirm = () => true;
    window.fixtureLoggedOutStatusReads = 0;
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, options) => {
      const result = await originalFetch(input, options);
      if (input === "/api/status" && result.ok) {
        const originalText = result.text.bind(result);
        result.text = async () => {
          const text = await originalText();
          if (JSON.parse(text).extras?.connected === false) window.fixtureLoggedOutStatusReads++;
          return text;
        };
      }
      return result;
    };
  })()`);
  await waitText("Disconnect");
  await clickText("Disconnect");
  await waitFor("window.fixtureLoggedOutStatusReads >= 2");
  await evaluate("new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)))");
  await waitText("JioTV+ logout could not be made durable", 3000);
  console.log("destination-logout-warning-retained");
}
ws.close();
