<script>
  import { onMount, onDestroy } from "svelte";
  import { api, channelView, invalidateChannels, loadChannels } from "../lib/api.js";
  import CopyField from "../lib/CopyField.svelte";
  import JioTVLogin from "../lib/JioTVLogin.svelte";
  import ExtrasLogin from "../lib/ExtrasLogin.svelte";
  import FastwayLogin from "../lib/FastwayLogin.svelte";
  import PlayboxLogin from "../lib/PlayboxLogin.svelte";
  import AirtelLogin from "../lib/AirtelLogin.svelte";
  import TataPlayLogin from "../lib/TataPlayLogin.svelte";
  import { plainHttpOrigin } from "../lib/origin.js";
  import { deriveTlsOnboarding } from "../lib/tlsOnboarding.js";
  import {
    TransferGeneration,
    TransferUnknownError,
    bytesToBase64,
    passphraseProblem,
    transferAllowed as isTransferAllowed,
    transferImportOutcome,
    transferProviderLabel,
    transferResponseError,
    transferTransportProblem,
  } from "../lib/transfer.js";

  let { importOutcome, beginProviderImport, finishProviderImport, clearProviderImport } = $props();

  let status = $state(null);
  let error = $state("");
  let logoutWarning = $state(null);
  let pw = $state({ current: "", next: "", message: "", ok: false });
  let providerBusy = $state("");
  // Public HTTPS readiness from GET /tls/status. Null means we could not read
  // it, so the HTTPS card stays hidden rather than showing stale info.
  let tlsInfo = $state(null);
  // Only a password-protected admin session may move provider credentials.
  let authInfo = $state(null);
  let authInfoFailed = $state(false);
  // Fail closed until onMount confirms the browser's secure-context status.
  let secureContext = $state(false);

  // Provider-login transfer (separate from ordinary settings backups). The
  // passphrase lives only in these component variables and is cleared whenever
  // an operation finishes; nothing is written to storage or the URL.
  let transferOpen = $state(false);
  let transferMode = $state("export");
  let transferProviders = $state({ jiotv: true, jiotv_plus: true });
  let transferPassphrase = $state("");
  let transferConfirm = $state("");
  let transferError = $state("");
  let transferMessage = $state("");
  let localTransferBusy = $state(false);
  const transferBusy = $derived(localTransferBusy || importOutcome === "pending");
  let transferFileName = $state("");
  let transferFileBytes = $state(null);
  let transferPreview = $state(null);
  let transferSelected = $state({});
  const transferGeneration = new TransferGeneration();

  // Proxy- and tunnel-aware onboarding plan. Reuses the server's public origin
  // so an external HTTPS session never links to the internal TLS port.
  let tlsCard = $derived.by(() => deriveTlsOnboarding(location, status, tlsInfo));

  const activeProvider = $derived.by(() => {
    const product = status?.catalogue?.activeProduct;
    if (product === "extras") return "jiotv_plus";
    if (!product || product === "tv") return "jiotv";
    return product;
  });

  const viewQuery = $derived(activeProvider === "jiotv" && channelView.get() === "all" ? "?availability=all" : "");

  async function refresh() {
    // AbortController works on the browsers this build targets; the newer one-shot timeout
    // helper does not, so build the signal and the timer explicitly.
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 20_000);
    try {
      status = await api("/api/status", { signal: controller.signal });
      error = "";
    } catch (err) {
      error = err.message;
    } finally {
      clearTimeout(timer);
    }
  }

  // The certificate fingerprint and HTTPS port are public, so this needs no
  // session. On any failure the HTTPS card is simply not shown.
  async function loadTls() {
    try {
      tlsInfo = await api("/tls/status");
    } catch {
      tlsInfo = null;
    }
  }

  async function loadAuthInfo() {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 20_000);
    try {
      authInfo = await api("/api/auth/state", { signal: controller.signal });
      authInfoFailed = false;
    } catch {
      authInfo = null;
      authInfoFailed = true;
    } finally {
      clearTimeout(timer);
    }
  }

  const transferTransport = $derived(transferTransportProblem(location, secureContext));
  const transferGate = $derived(
    authInfo !== null && isTransferAllowed(authInfo) && transferTransport === "",
  );
  const transferAvailable = $derived(
    status?.providerTransfer || {
      jiotv: status?.jiotv?.loggedIn === true,
      jiotv_plus: status?.extras?.connected === true,
    },
  );

  function clearTransferSecrets() {
    transferGeneration.invalidate();
    transferPassphrase = "";
    transferConfirm = "";
    transferFileBytes = null;
    transferFileName = "";
    transferPreview = null;
    transferSelected = {};
  }

  // Bounds both the fetch and the response body read. The server's KDF work is short, so a
  // transfer that takes longer than this is stalled rather than merely slow.
  const TRANSFER_TIMEOUT_MS = 20000;

  function transferErrorText(err) {
    return err instanceof Error && err.message ? err.message : "The request failed.";
  }

  function formatExpiry(ms) {
    return ms ? new Date(ms).toLocaleString() : "No published expiry";
  }

  // The transfer endpoints require a same-origin custom header in addition to
  // the HttpOnly admin cookie, which a cross-site form cannot send.
  async function transferFetch(path, body, consume) {
    if (!transferGate) {
      throw new Error(
        transferTransport || "A confirmed admin session is required for provider login transfer.",
      );
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), TRANSFER_TIMEOUT_MS);
    let res;
    try {
      res = await fetch(path, {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/json",
          "X-OpenStream-CSRF": "1",
        },
        body: JSON.stringify(body),
        signal: controller.signal,
      });
    } catch {
      clearTimeout(timer);
      throw new TransferUnknownError(
        "The transfer request did not complete, so its outcome is unknown.",
      );
    }
    try {
      if (!res.ok) {
        let text = "";
        try {
          text = await res.text();
        } catch {
          throw new TransferUnknownError(
            "The transfer response ended before it could be read, so its outcome is unknown.",
          );
        }
        throw transferResponseError(res.status, text, res.statusText);
      }
      try {
        return await consume(res);
      } catch (err) {
        if (err?.name === "AbortError" || err instanceof TypeError) {
          throw new TransferUnknownError(
            "The transfer response did not finish, so its outcome is unknown.",
          );
        }
        throw err;
      }
    } finally {
      clearTimeout(timer);
    }
  }

  async function exportLogins() {
    transferError = "";
    transferMessage = "";
    const problem =
      passphraseProblem(transferPassphrase) ||
      (transferPassphrase !== transferConfirm ? "The passphrases do not match." : "");
    if (problem) {
      transferError = problem;
      return;
    }
    const providers = Object.keys(transferProviders).filter((id) => transferProviders[id] && transferAvailable[id]);
    if (providers.length === 0) {
      transferError = "Choose at least one provider.";
      return;
    }
    localTransferBusy = true;
    try {
      const blob = await transferFetch(
        "/api/provider-login-transfer/export",
        {
          passphrase: transferPassphrase,
          providers,
        },
        (res) => res.blob(),
      );
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = "openstream-provider-login.ostv";
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      transferMessage =
        "Encrypted login file downloaded. Keep it and its passphrase private.";
      transferPassphrase = "";
      transferConfirm = "";
    } catch (err) {
      transferError = transferErrorText(err);
    } finally {
      localTransferBusy = false;
    }
  }

  async function chooseImportFile(event) {
    if (transferBusy) return;
    clearProviderImport();
    transferGeneration.invalidate();
    const token = transferGeneration.begin();
    transferError = "";
    transferMessage = "";
    transferPreview = null;
    transferSelected = {};
    transferFileBytes = null;
    transferFileName = "";
    const file = event.target.files?.[0];
    if (!file) return;
    if (file.size > 256 * 1024) {
      transferError = "That file is larger than a provider login transfer can be.";
      return;
    }
    try {
      const bytes = new Uint8Array(await file.arrayBuffer());
      if (!transferGeneration.isCurrent(token)) return;
      transferFileBytes = bytes;
      transferFileName = file.name;
    } catch (err) {
      if (!transferGeneration.isCurrent(token)) return;
      transferError = transferErrorText(err);
    }
  }

  async function previewImport() {
    if (transferBusy) return;
    clearProviderImport();
    transferError = "";
    transferMessage = "";
    const problem = passphraseProblem(transferPassphrase);
    if (problem) {
      transferError = problem;
      return;
    }
    if (!transferFileBytes) {
      transferError = "Choose the encrypted login file first.";
      return;
    }
    const token = transferGeneration.begin();
    localTransferBusy = true;
    try {
      const preview = await transferFetch(
        "/api/provider-login-transfer/preview",
        {
          passphrase: transferPassphrase,
          file: bytesToBase64(transferFileBytes),
        },
        (res) => res.json(),
      );
      if (!transferGeneration.isCurrent(token)) return;
      transferPreview = preview;
      transferSelected = {};
      for (const session of transferPreview.sessions || []) {
        if (!session.expired && !session.replacesExisting && !session.providerDisabled) {
          transferSelected[session.provider] = true;
        }
      }
    } catch (err) {
      if (!transferGeneration.isCurrent(token)) return;
      transferError = transferErrorText(err);
      transferPreview = null;
    } finally {
      if (transferGeneration.isCurrent(token)) localTransferBusy = false;
    }
  }

  async function confirmImport() {
    if (transferBusy) return;
    transferError = "";
    transferMessage = "";
    const providers = Object.keys(transferSelected).filter((id) => transferSelected[id]);
    if (providers.length === 0) {
      transferError = "Choose at least one provider to import.";
      return;
    }
    const problem = passphraseProblem(transferPassphrase);
    if (problem) {
      transferError = problem;
      return;
    }
    if (!transferFileBytes) {
      transferError = "Choose the encrypted login file first.";
      return;
    }
    if (!transferPreview) {
      transferError = "Preview the current file before importing.";
      return;
    }
    const token = transferGeneration.current();
    const operation = beginProviderImport();
    if (operation === null) return;
    let outcome = "failed";
    let failure = "";
    try {
      await transferFetch(
        "/api/provider-login-transfer/import",
        {
          passphrase: transferPassphrase,
          file: bytesToBase64(transferFileBytes),
          providers,
        },
        async (res) => {
          // A 2xx already proves this attempt committed; drain the small body under the same
          // deadline without turning a truncated body into a false failure.
          try {
            await res.arrayBuffer();
          } catch {
            // The status line is the commit evidence.
          }
        },
      );
      outcome = "success";
    } catch (err) {
      outcome = transferImportOutcome(err);
      if (outcome === "failed") failure = transferErrorText(err);
    }
    if (!finishProviderImport(operation, outcome)) return;
    if (transferGeneration.isCurrent(token)) {
      if (outcome === "success" || outcome === "committed") clearTransferSecrets();
      else if (outcome === "failed") transferError = failure;
      // Do not keep the outcome or credential clearing behind the status request.
      void loginChanged();
    } else {
      // Settings was left; refresh the shell without touching the abandoned form.
      invalidateChannels();
      providerChanged();
    }
  }

  function providerChanged() {
    window.dispatchEvent(new CustomEvent("openstream:provider-changed"));
    window.dispatchEvent(new CustomEvent("openstream:extras-changed"));
  }

  function beforeUnload(event) {
    if (!localTransferBusy) return;
    event.preventDefault();
    event.returnValue = "";
  }

  async function activate(provider) {
    if (providerBusy) return;
    providerBusy = provider;
    error = "";
    try {
      await api("/api/providers/activate", { method: "POST", body: { provider } });
      await loginChanged();
    } catch (err) {
      error = err.message;
    } finally {
      providerBusy = "";
    }
  }

  async function loginChanged() {
    await refresh();
    // Not awaited: the provider change already succeeded and must be reported promptly. A
    // channel-refresh failure is still surfaced instead of being silently swallowed.
    void loadChannels(true).catch(() => {
      error =
        "The channel list could not be refreshed after the provider change. Reload the page to try again.";
    });
    providerChanged();
  }

  async function logout(which) {
    const labels = {
      jiotv: "JioTV",
      extras: "JioTV+",
      fastway: "Fastway",
      playbox: "PlayboxTV",
      vzy: "VZY",
      airtel: "Airtel Xstream",
      tataplay: "Tata Play",
    };
    if (!confirm(`Log out of ${labels[which] ?? which}?`)) return;
    try {
      await api(`/api/${which}/logout`, { method: "POST" });
      if (logoutWarning?.provider === which) logoutWarning = null;
      await loginChanged();
    } catch (err) {
      // Status refreshes must not clear a warning about a logout that already committed.
      if (err.committed) {
        logoutWarning = { provider: which, message: err.message };
        await loginChanged();
      } else {
        error = err.message;
      }
    }
  }

  // Typing the unlock code into the channel search box (Channels.svelte)
  // dispatches this once it succeeds, so this section can appear without a
  // reload.
  window.addEventListener("openstream:extras-changed", refresh);
  onDestroy(() => {
    window.removeEventListener("openstream:extras-changed", refresh);
    window.removeEventListener("beforeunload", beforeUnload);
    clearTransferSecrets();
  });

  async function rotateKey() {
    if (!confirm("Make a new access key? Every player using the current playlist URL will stop working until you give it the new one.")) return;
    try {
      status = await api("/api/key/rotate", { method: "POST" });
    } catch (err) {
      error = err.message;
    }
  }

  async function changePassword(event) {
    event.preventDefault();
    try {
      await api("/api/account/password", { method: "POST", body: { current: pw.current, new: pw.next } });
      pw = { current: "", next: "", message: "Password changed. Other browsers are signed out.", ok: true };
    } catch (err) {
      pw.message = err.message;
      pw.ok = false;
    }
  }

  // On phones the sidebar is hidden, so this is the only web-session sign-out.
  async function signOutBrowser() {
    try {
      await api("/api/auth/logout", { method: "POST" });
    } catch (err) {
      error = err.message;
      return;
    }
    location.reload();
  }

  // IPTV clients often reject a self-signed certificate, so when this page was
  // opened on the server's own HTTPS port, offer the plain-HTTP origin instead.
  let iptvOrigin = $derived(plainHttpOrigin(location, status));

  onMount(() => {
    secureContext = window.isSecureContext;
    window.addEventListener("beforeunload", beforeUnload);
    refresh();
    loadTls();
    loadAuthInfo();
  });
</script>

{#if error}<p class="error" role="alert">{error}</p>{/if}
{#if logoutWarning}<p class="error" role="alert">{logoutWarning.message}</p>{/if}

{#if status}
  <section class="group" aria-labelledby="group-providers">
    <header class="group-head">
      <h2 id="group-providers">Provider login</h2>
      <p class="muted">Sign in to the provider whose channels you want. Only the active provider's catalogue is listed.</p>
    </header>
    <div class="cols">
    <section class="card">
      <div class="card-head">
        <h2>JioTV</h2>
        <span class="pill stable">Stable</span>
        {#if activeProvider === "jiotv"}<span class="pill active">Active</span>{/if}
      </div>
      {#if status.jiotv.loggedIn}
        <p class="ok">Logged in</p>
        {#if activeProvider !== "jiotv"}
          <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("jiotv")}>Use JioTV</button>
        {/if}
        {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("jiotv")}>Log out</button>{/if}
      {:else}
        <p class="muted">Log in with a JioTV mobile number.</p>
        <JioTVLogin ondone={loginChanged} />
        {#if status.jiotv.savedLogin && !status.logoutDisabled}
          <button class="btn" onclick={() => logout("jiotv")}>Clear saved login</button>
        {/if}
      {/if}
    </section>

      {#if status.extras.enabled}
        <section class="card">
          <div class="card-head">
            <h2>JioTV+ <span class="pill stable">Stable</span></h2>
            {#if activeProvider === "jiotv_plus"}<span class="pill active">Active</span>{/if}
          </div>
          {#if status.extras.connected}
            <p class="ok">Connected</p>
            {#if activeProvider !== "jiotv_plus"}
              <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("jiotv_plus")}>Use JioTV+</button>
            {/if}
            {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("extras")}>Disconnect</button>{/if}
          {:else}
            <p class="muted">Use the JioFiber or AirFiber mobile number.</p>
            <ExtrasLogin ondone={loginChanged} />
            {#if status.extras.savedLogin && !status.logoutDisabled}
              <button class="btn" onclick={() => logout("extras")}>Disconnect</button>
            {/if}
          {/if}
        </section>
      {/if}

      <section class="card">
        <div class="card-head">
          <h2>Fastway <span class="pill stable">Stable</span></h2>
          {#if activeProvider === "fastway"}<span class="pill active">Active</span>{/if}
        </div>
        {#if status.fastway.connected}
          <p class="ok">Connected</p>
          {#if activeProvider !== "fastway"}
            <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("fastway")}>Use Fastway</button>
          {/if}
          {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("fastway")}>Disconnect</button>{/if}
        {:else}
          <p class="muted">Use the Fastway username and password for your subscription.</p>
          <FastwayLogin ondone={loginChanged} />
        {/if}
      </section>

      {#if status.playbox?.enabled}
        <section class="card">
          <div class="card-head">
            <h2>PlayboxTV <span class="pill beta">Beta</span></h2>
            {#if activeProvider === "playbox"}<span class="pill active">Active</span>{/if}
          </div>
          {#if status.playbox?.connected}
            <p class="ok">Connected</p>
            {#if activeProvider !== "playbox"}
              <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("playbox")}>Use PlayboxTV</button>
            {/if}
            {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("playbox")}>Disconnect</button>{/if}
          {:else}
            <p class="muted">Use the PlayboxTV mobile number.</p>
            <PlayboxLogin ondone={loginChanged} />
          {/if}
        </section>
      {/if}

      {#if status.vzy?.enabled}
        <section class="card">
          <div class="card-head">
            <h2>VZY <span class="pill beta">Beta</span></h2>
            {#if activeProvider === "vzy"}<span class="pill active">Active</span>{/if}
          </div>
          <p class="muted">Free-tier channels only; no account is required.</p>
          {#if status.vzy?.connected}
            <p class="ok">Free tier available</p>
            {#if activeProvider !== "vzy"}
              <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("vzy")}>Use VZY</button>
            {/if}
          {:else}
            <p class="muted">The anonymous session is not ready. It is retried automatically.</p>
          {/if}
        </section>
      {/if}

      {#if status.airtel?.enabled}
        <section class="card">
          <div class="card-head">
            <h2>Airtel Xstream <span class="pill beta">Beta</span></h2>
            {#if activeProvider === "airtel"}<span class="pill active">Active</span>{/if}
          </div>
          {#if status.airtel?.connected}
            <p class="ok">Connected</p>
            {#if activeProvider !== "airtel"}
              <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("airtel")}>Use Airtel Xstream</button>
            {/if}
            {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("airtel")}>Disconnect</button>{/if}
          {:else}
            <p class="muted">Use the Airtel mobile number for your Xstream subscription.</p>
            <AirtelLogin ondone={loginChanged} />
          {/if}
        </section>
      {/if}

      {#if status.tataplay?.enabled}
        <section class="card">
          <div class="card-head">
            <h2>Tata Play <span class="pill beta">Beta</span></h2>
            {#if activeProvider === "tataplay"}<span class="pill active">Active</span>{/if}
          </div>
          {#if status.tataplay?.connected}
            <p class="ok">Connected</p>
            {#if activeProvider !== "tataplay"}
              <button class="btn" disabled={providerBusy !== ""} onclick={() => activate("tataplay")}>Use Tata Play</button>
            {/if}
            {#if !status.logoutDisabled}<button class="btn" onclick={() => logout("tataplay")}>Disconnect</button>{/if}
          {:else}
            <p class="muted">Use the Tata Play mobile number for your subscription.</p>
            <TataPlayLogin ondone={loginChanged} />
          {/if}
        </section>
      {/if}

    </div>
  </section>

  <section class="group" aria-labelledby="group-transfer">
    <header class="group-head">
      <h2 id="group-transfer">Move provider login</h2>
      <p class="muted">
        Export a still-valid JioTV or JioTV+ login from this server and import it on another
        OpenStream TV installation without another OTP, when the provider accepts the session.
        This is separate from a settings backup.
      </p>
    </header>
    <div class="cols">
      <section class="card">
        {#if transferGate}
          <h2>Encrypted login file</h2>
          <p class="muted">
            The file is encrypted with a passphrase or six-digit PIN. Anyone with the file and
            that secret can use the transferred logins until the provider expires or revokes
            them. A six-digit PIN is easier to guess offline than a long passphrase, so keep the
            export private.
          </p>
          <div class="card-actions">
            <button
              class="btn"
              disabled={transferBusy}
              class:active={transferOpen && transferMode === "export"}
              onclick={() => {
                transferMode = "export";
                clearProviderImport();
                transferError = "";
                transferMessage = "";
                clearTransferSecrets();
                transferProviders = {
                  jiotv: transferAvailable.jiotv === true,
                  jiotv_plus: transferAvailable.jiotv_plus === true,
                };
                transferOpen = true;
              }}>Export login</button>
            <button
              class="btn"
              disabled={transferBusy}
              class:active={transferOpen && transferMode === "import"}
              onclick={() => {
                transferMode = "import";
                clearProviderImport();
                transferError = "";
                transferMessage = "";
                clearTransferSecrets();
                transferOpen = true;
              }}>Import login</button>
          </div>

          {#if transferOpen && transferMode === "export"}
            <div class="transfer-form">
              <p class="muted">Choose which signed-in provider to include.</p>
              <label class="check">
                <input type="checkbox" bind:checked={transferProviders.jiotv} disabled={!transferAvailable.jiotv} />
                JioTV {#if !transferAvailable.jiotv}<span class="muted">(no saved login)</span>{/if}
              </label>
              <label class="check">
                <input type="checkbox" bind:checked={transferProviders.jiotv_plus} disabled={!transferAvailable.jiotv_plus} />
                JioTV+ {#if !transferAvailable.jiotv_plus}<span class="muted">(no saved login)</span>{/if}
              </label>
              <input
                class="input"
                type="password"
                autocomplete="new-password"
                placeholder="6-digit PIN or passphrase (12+ characters)"
                bind:value={transferPassphrase}
              />
              <input
                class="input"
                type="password"
                autocomplete="new-password"
                placeholder="Repeat PIN or passphrase"
                bind:value={transferConfirm}
              />
              <button class="btn" disabled={transferBusy} onclick={exportLogins}>
                {transferBusy ? "Encrypting…" : "Download encrypted file"}
              </button>
            </div>
          {/if}

          {#if transferOpen && transferMode === "import"}
            <div class="transfer-form">
              <p class="muted">
                Pick a file exported by OpenStream TV. Nothing is saved until you review the
                preview and confirm.
              </p>
              <input class="input" type="file" accept=".ostv,application/octet-stream" onchange={chooseImportFile} disabled={transferBusy} />
              {#if transferFileName}<p class="muted small">Selected: {transferFileName}</p>{/if}
              <input
                class="input"
                type="password"
                autocomplete="new-password"
                placeholder="PIN or passphrase for this file"
                bind:value={transferPassphrase}
              />
              <button class="btn" disabled={transferBusy || !transferFileBytes} onclick={previewImport}>
                {transferBusy ? "Checking…" : "Preview import"}
              </button>

              {#if transferPreview}
                <div class="preview">
                  {#each transferPreview.sessions || [] as session (session.provider)}
                    <label class="check">
                      <input
                        type="checkbox"
                        bind:checked={transferSelected[session.provider]}
                        disabled={session.expired || session.replacesExisting || session.providerDisabled}
                      />
                      <span>
                        <strong>{transferProviderLabel(session.provider)}</strong>
                        <span class="muted">
                          · Expires: {formatExpiry(session.expiresAtEpochMillis)}
                          {#if session.expired} · Expired; sign in again{/if}
                          {#if session.replacesExisting} · An existing saved login will not be overwritten; sign out first{/if}
                          {#if session.providerDisabled} · This provider is disabled on this server{/if}
                          {#if session.deviceBound} · Issued on another installation; the provider may require sign-in again{/if}
                        </span>
                      </span>
                    </label>
                  {/each}
                  {#each transferPreview.warnings || [] as warning}
                    <p class="muted small">{warning}</p>
                  {/each}
                  <button class="btn" disabled={transferBusy} onclick={confirmImport}>
                    {transferBusy ? "Importing…" : "Confirm import"}
                  </button>
                </div>
              {/if}
            </div>
          {/if}

          {#if transferError}<p class="error" role="alert">{transferError}</p>{/if}
          {#if transferMessage}<p class="ok" role="status">{transferMessage}</p>{/if}
          {#if importOutcome === "pending"}
            <p class="muted" role="status">Importing provider login…</p>
          {:else if importOutcome === "success"}
            <p class="ok" role="status">Provider login imported. If the provider rejects it, sign in again.</p>
          {:else if importOutcome === "committed"}
            <p class="error" role="alert">The server saved this provider login but could not confirm the write was durable. Check the connection before relying on it after a restart.</p>
          {:else if importOutcome === "unknown"}
            <p class="error" role="alert">The import request did not complete, so the result is unknown. Check the provider status before trying again.</p>
          {:else if importOutcome === "failed" && !transferError}
            <p class="error" role="alert">The server refused the import. Check the provider status before retrying.</p>
          {/if}
        {:else if transferTransport}
          <h2>Provider login transfer unavailable</h2>
          <p class="muted">{transferTransport}</p>
        {:else if authInfoFailed}
          <h2>Could not check the admin session</h2>
          <p class="muted">
            The admin session check failed, so provider login transfer stays unavailable.
          </p>
          <button class="btn" onclick={loadAuthInfo}>Retry</button>
        {:else if authInfo === null}
          <h2>Checking the admin session…</h2>
          <p class="muted">
            Provider login transfer stays unavailable until this page confirms a
            password-protected admin session.
          </p>
        {:else}
          <h2>Provider login transfer unavailable</h2>
          <p class="muted">
            {transferTransport ||
              "A confirmed password-protected admin session is required. A playlist key or an open-access server cannot move provider logins."}
          </p>
        {/if}
      </section>
    </div>
  </section>

  <section class="group" aria-labelledby="group-playlist">
    <header class="group-head">
      <h2 id="group-playlist">IPTV playlist &amp; EPG</h2>
      <p class="muted">Add these to your TV's IPTV app. Anyone with the playlist URL can watch, so keep it private.</p>
    </header>
    <div class="cols">
      <section class="card">
        <h2>Playlist and guide links</h2>
        <CopyField label="Playlist" value={iptvOrigin + status.playlistPath + viewQuery} />
        <CopyField label="EPG" value={iptvOrigin + status.epgPath + viewQuery} />
        {#if !status.epg}<p class="muted small">The EPG file is off on this server (option <code>epg</code>).</p>{/if}
        <button class="btn danger" onclick={rotateKey}>Make a new key</button>
      </section>
    </div>
  </section>

  {#if tlsInfo}
    <section class="group" aria-labelledby="group-https">
      <header class="group-head">
        <h2 id="group-https">HTTPS</h2>
        <p class="muted">Protected and encrypted streams need a secure, trusted connection between the viewing device and this server.</p>
      </header>
      <div class="cols">
        <section class="card">
          {#if tlsCard.mode === "external" || tlsCard.mode === "external-https"}
            {#if location.protocol === "http:"}
              <h2>HTTPS is available externally</h2>
              <p class="muted">
                Open <a href={tlsCard.httpsUrl}>{tlsCard.httpsUrl}</a> for the secured public address.
                No local certificate needs to be installed or trusted.
              </p>
            {:else}
              <h2>HTTPS is provided externally</h2>
              <p class="muted">
                This page is already secured by <strong>{tlsCard.httpsUrl}</strong>. No local certificate
                needs to be installed or trusted for this address.
              </p>
            {/if}
            {#if tlsCard.mode === "external-https" && tlsInfo.tls}
              <p class="muted note">
                Direct LAN access over HTTPS is separate and may still need the server's certificate.
              </p>
            {/if}
          {:else if tlsCard.mode === "off"}
            <h2>HTTPS is off</h2>
            {#if tlsCard.loopback}
              <p class="muted">localhost HTTP is already a secure context for protected playback. Start the server with <code>ost serve --tls</code> only when other devices need HTTPS.</p>
            {:else}
              <p class="muted">Start the server with <code>ost serve --tls</code> to serve the app over HTTPS, which protected playback in a browser needs.</p>
            {/if}
          {:else}
            <h2>{tlsCard.mode === "localhost-http" ? "HTTPS is optional on this device" : "HTTPS is available"}</h2>
            <CopyField label="HTTPS address" value={tlsCard.httpsUrl} />
            {#if tlsCard.mode === "localhost-http"}
              <p class="muted">localhost over HTTP is already a secure context, so this HTTPS address is optional.</p>
            {:else}
              <p class="muted">The server presents its own certificate. A viewing device must trust it before protected playback works over HTTPS.</p>
            {/if}
            {#if tlsInfo.fingerprint && tlsCard.showDownload}
              <CopyField label="Certificate SHA-256 fingerprint" value={tlsInfo.fingerprint} />
            {/if}
            <div class="card-actions">
              {#if tlsCard.showDownload}
                <a class="btn" href="/tls/cert.pem" download>Download certificate</a>
              {/if}
              <a class="btn" href={tlsCard.httpsUrl}>Open HTTPS</a>
            </div>
            {#if tlsCard.showTrust}
              <p class="muted note">
                The device you watch on must trust this certificate (from the download above) before protected
                playback works over HTTPS.
              </p>
              <p class="muted note">
                To verify it, compare the fingerprint with <code>ost tls info</code> over a trusted channel such as
                SSH. A page served over HTTP cannot authenticate the certificate by itself.
              </p>
            {/if}
          {/if}
        </section>
      </div>
    </section>
  {/if}

  <section class="group" aria-labelledby="group-security">
    <header class="group-head">
      <h2 id="group-security">Security</h2>
      <p class="muted">The password you use to sign in to this web UI.</p>
    </header>
    <div class="cols">
      <section class="card">
        <h2>This browser</h2>
        <p class="muted">Ends the admin session on this device. Connected providers keep their saved sign-in.</p>
        <button class="btn" onclick={signOutBrowser}>Sign out</button>
      </section>
      <section class="card">
        <h2>Admin password</h2>
        <form onsubmit={changePassword}>
          <input class="input" type="password" placeholder="Current password" autocomplete="current-password" bind:value={pw.current} required />
          <input class="input" type="password" placeholder="New password (8+ characters)" autocomplete="new-password" minlength="8" bind:value={pw.next} required />
          <button class="btn">Change password</button>
          <p class:ok={pw.ok} class:error={!pw.ok} role="status">{pw.message}</p>
        </form>
      </section>
    </div>
  </section>
  <p class="muted small">
    OpenStream TV {status.version} ·
    <a class="discord" href="https://discord.gg/Xn3bUsBCZU" target="_blank" rel="noreferrer">Join the Discord</a>
  </p>
{:else if !error}
  <p class="muted">Loading…</p>
{/if}

<style>
  /* Stretch so cards sharing a row match the tallest one instead of leaving
     a hole beside a short card. */
  .cols { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); align-items: stretch; }
  section { display: flex; flex-direction: column; gap: 12px; align-items: flex-start; }
  section > :global(*) { max-width: 100%; }
  .group { align-items: stretch; gap: 14px; margin-bottom: 26px; }
  .group-head { display: grid; gap: 3px; padding-bottom: 10px; border-bottom: 1px solid var(--border); }
  .group-head h2 {
    margin: 0;
    color: var(--muted);
    font-size: 12px;
    font-weight: 750;
    letter-spacing: 0.08em;
    text-transform: uppercase;
  }
  .group-head p { margin: 0; font-size: 13px; }
  .discord { color: var(--accent); font-weight: 650; }
  .card-head { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
  .card-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
  h2 { margin: 0; font-size: 17px; }
  .pill {
    padding: 1px 8px;
    border: 1px solid var(--border);
    border-radius: 999px;
    color: var(--muted);
    font-size: 10px;
    font-weight: 750;
    letter-spacing: 0.04em;
    line-height: 1.6;
    text-transform: uppercase;
  }
  .pill.active { color: var(--ok); border-color: color-mix(in srgb, var(--ok) 45%, transparent); }
  .pill.stable { color: var(--text); border-color: color-mix(in srgb, var(--text) 30%, transparent); }
  .pill.beta {
    color: var(--extras);
    border-color: color-mix(in srgb, var(--extras) 45%, transparent);
    background: color-mix(in srgb, var(--extras) 12%, transparent);
  }
  p { margin: 0; }
  form { display: flex; flex-direction: column; gap: 10px; width: 100%; align-items: flex-start; }
  .small { font-size: 13px; margin-top: 16px; }
  .note { font-size: 13px; }
  .transfer-form { display: flex; flex-direction: column; gap: 10px; width: 100%; align-items: flex-start; }
  .preview { display: flex; flex-direction: column; gap: 8px; width: 100%; padding: 10px; border: 1px solid var(--border); border-radius: 10px; }
  .check { display: flex; gap: 8px; align-items: flex-start; font-size: 14px; line-height: 1.45; }
  .check input { margin-top: 3px; }
  .btn.active { outline: 2px solid var(--accent); outline-offset: 1px; }
  code { background: var(--surface-2); padding: 1px 5px; border-radius: 5px; }
</style>
