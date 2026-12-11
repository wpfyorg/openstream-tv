# Add-on channel de-duplication: kernel, same-Bridge identity and combined-catalogue integration

Status: implemented for the TV add-on section. The dedupe kernel (`AddonChannelDeduper.kt`), the
same-Bridge identity adapter and the bounded collector (`AddonCombinedChannels.kt`) exist in this
tree with offline tests; the optional combined list is wired into the TV add-on browser only.
Nothing here changes the add-on protocol, transport, or normal per-install browsing.

## Problem

Three distinct Bridge installs — Devs Choice, Live TV and Sports TV — each publish live-TV
catalogues whose item ids overlap heavily. The ids are add-on-local: the same number in two
installs can be two different channels, and two different numbers can be the same channel. Naively
keying on item id would merge the wrong channels; ignoring ids entirely shows the same broadcaster
three times.

## The kernel

`tv.own.owntv.features.addons.AddonChannelDeduper` is pure, synchronous Kotlin: no Android,
network, coroutine or clock input. The same candidate list always produces the same groups,
whatever order the rows arrived in.

### Identity rules

Two catalogue rows are the same channel **only with proof**:

1. **One install is one namespace.** The same item id and item type inside one install is one
   channel whichever of that install's catalogues listed it.
2. **Verified broadcaster ids merge across installs** — both rows carry a namespace + id pair the
   integration has verified against one canonical registry. Unverified or differently-namespaced
   ids never merge.
3. **A verified same-source namespace merges across installs of one deployment.** Distinct
   installs of the same add-on deployment — for example several Bridge profiles on one HTTPS
   origin whose manifests advertise the deployment's documented id-prefix family and whose item
   ids the integration has confirmed to use it — carry a namespace token the integration computed
   from those verified facts (a fixed-length digest of the origin plus the catalogue and item route
   type; no URL, decoded id payload or origin ever enters the token). Two rows merge only with the
   same token, the same original item route type, the exact opaque item id and the exact normalized
   display name; divergent names, tokens, types or any known-divergent qualifier keep the rows
   separate, and a conflicted identity inside one install never bridges through the token. The
   token is compared opaquely in memory: the id payload is never decoded, logged or persisted.
4. **Otherwise, exact name + full qualifiers merge**: the normalized display name and the country,
   language, feed and region must all be present and equal on both sides.

Everything else stays separate: equal item ids across installs without a verified shared namespace,
SD/HD and +1 feed variants, different languages, countries or regions, radio and event rows, and
ambiguous labels with partial qualifiers. The trade-off is deliberate: a wrong merge can play the
wrong channel; a missed merge only shows two rows.

Qualifiers are structured facts the caller already knows (a maintained broadcaster mapping or
structured metadata). The kernel never parses them out of display names — "Star Sports 1 HD" is a
label, not evidence.

### Determinism and conflicts

- Merge keys are exact equality classes over proven facts. Merging is never transitive through a
  third row and never bridges conflicting evidence: rows that disagree on broadcaster id or on any
  qualifier land in different keys. A same-source namespace token whose member rows disagree on a
  label or proof qualifier is barred from bridging for the same reason.
- A group's chosen row (its playback identity) is the provenance-lexicographic minimum of its
  members; groups themselves are sorted deterministically. Nothing depends on input order.
- Inside one install, rows sharing an item id across catalogues are combined deterministically.
  When those rows disagree on a name or on a proof qualifier (say one catalogue labels the item
  `sd` and another `hd`), the identity is **conflicted**: the kernel keeps the install's chosen
  row and its own label, and never merges the channel across installs. Conflict is never resolved
  by picking a value, so contradictory evidence cannot become a bridge that carries one catalogue's
  provenance under another catalogue's label. Case and whitespace variants of one value are not a
  conflict. Contradictory broadcaster ids or kinds for one item identity, or two different rows
  under one exact provenance, are rejected as invalid input rather than resolved by arrival order.

### Data hygiene

Candidates and provenance records carry **identifiers only**: install id, catalogue type/id, item
type/id, plus display name, kind and structured qualifiers. Opaque Bridge IDs can encode upstream
references, so the app keeps processed locators in the encrypted cache and uses them only for
requests back to the original install. No stream addresses or credentials are fetched or saved by
processing. Failures use fixed
`AddonFailure` names and never echo request content.

Request identity is always source-scoped: `AddonChannelProvenance.scopedRequestKey()` is
`installId / catalogType / catalogId / itemType / itemId`. An item id is never interpreted outside
the install, catalogue and type it came from — including classic-shape `other`-typed TV entries,
whose types are preserved verbatim for playback.

## Integration (implemented)

Open **Add-ons** and choose **Process channels**. Once it finishes, go to **Live TV → Sources →
Add-on channels playlist**. With a remote, press Up from the first Live TV channel row to focus
**Sources**, then press OK. The catalogue becomes a selectable source in the same Live TV list,
with the same Media3 player, video surface and controls as native provider playback. Hold OK on a
channel to choose a proven alternate source manually. Processing never replaces existing providers
or M3U playlists, and does not write these temporary display rows to the watch history or guide.

The last usable result is encrypted in app-private no-backup storage for the processing profile and
bound to the exact installed add-ons. It survives relaunch; choosing the source doesn’t start another
scan. The TV Guide projects the same cached rows in memory as ephemeral negative IDs: they are never
inserted into Room, never gain provider guide data, and never write watch history. Once processed,
Android can refresh it on a connected network approximately every six hours
while that adult profile is active. Android may defer the job. An unsuccessful or narrower partial
refresh keeps the last usable snapshot. Other profiles and Kids cannot use its locators.

### Collecting candidates

- Only installed add-ons' enumerable TV catalogues contribute (catalogue type `tv`, rows of item
  type `tv` **or** classic-shape `other`, both kept with their original stream/meta route types and
  install-scoped opaque ids, requested verbatim on tune). Bridge item IDs with the `cnc:` prefix
  and the base64url alphabet can be up to 3,840 characters; other item IDs keep the 1,024-character
  limit. The collector checks the actual encoded stream route against the unchanged 4,096-character
  URL limit before it keeps an entry. It does not decode these IDs or use them as display labels.
  If a route does not fit, the source is reported as partial. A catalogue that requires `search`, a
  required `genre`, or any extra this app cannot supply is not enumerable: it contributes nothing
  and its install is counted in the header's partial status — **counted even when that install has
  other enumerable catalogues**, so the status never hides a partially excluded install.
- Catalogue reads reuse the existing bounded, no-redirect transport: whole-read deadline and byte
  ceilings per request, at most two concurrent reads process-wide, and cancellation through the
  screen's job lifecycle. The quick preview reads up to four catalogues per install and 1,000
  candidates overall. The explicit Process action instead attempts all enumerable catalogues:
  up to 12,000 candidates, an 8-million-character retained input budget, 180 requests, and four
  minutes. It reserves row and character capacity across contributing installs rather than
  slicing a 1,694-row response into a tiny per-catalogue share. The preview's display windows and
  the native Live TV list's scrolling are independent of these limits. Per-page, per-skip and
  timeout limits still apply.
- **Read order**: enumerable catalogues shared across installs of one verified same-Bridge
  deployment are read before unique ones (shared count descending, catalogue id tiebreak), because
  same-deployment installs publish overlapping channels and a capped budget then captures the
  mergeable overlap first. First catalogues are interleaved across installs, so one slow install's
  catalogue group cannot consume the whole deadline before every other install's first catalogue
  was read. A same-id catalogue of an unrelated deployment never inflates the rank.
- Paging uses `skip` only when the catalogue advertises it, advances by the **raw returned page
  length** (before any TV filtering, so a catalogue mixing non-TV rows cannot skip over TV rows on
  later pages), and stops only at an observable empty page.
- **Skip-ignoring sources**: some Bridges return the same full row set no matter what `skip` is
  sent. Collection tracks the bounded set of raw item types and IDs per catalogue. A nonempty
  page with no new item identity (identical or reordered) is not an observed end. A page with new
  identities but no new TV candidate is still paging progress.
- **Unusable pages**: a page whose rows were all filtered out (non-TV types) or all invalid is
  never mistaken for the catalogue's end — later pages may still carry TV rows.
- **Repeated rows**: identical provenance rows from page repeats collapse before the kernel; a
  different label under the same provenance is kept first-wins rather than rejected.
- **Failed sources**: an install whose catalogue read fails is counted `failed` and skipped, never
  fatal. The combined list still renders from the sources that succeeded.
- **Removal or replacement**: changing the installed source identities invalidates the processed
  snapshot for display on the next open and for tuning immediately. Existing locators are never
  reinterpreted under a different manifest. Re-process in Add-ons or let the background refresh
  build a snapshot for the new installs.

### Honest status

The combined header states what actually happened: `complete` only when every eligible catalogue
was paged to an observable **empty** page within budget — no size contract is assumed, so a short
page is never mistaken for an end. A catalogue that is merely a full capped or unpageable response
— including one that does not advertise `skip` at all — was not read to an end and cannot be
labelled complete. A catalogue with an unsupported required filter contributes nothing and counts
its install as excluded. Anything else is `partial`, with fixed counts of failed, capped,
unpageable, need-search and unsupported-filter sources shown without echoing any URL or error
body. A partial list is never silently presented as whole.

### Playing a merged channel

Dedupe operates on catalogue rows only: no stream URL is requested, cached or persisted while the
combined list is browsed — collection touches catalogue reads only. Selecting a combined row opens
the channel with **Auto as the default** and one row per proven contributing source: full
provenance of every contributing row is retained for diagnostics, but exactly **one choice per
actual request route** (install, item type, item id) is exposed, so an item one install lists in
several catalogues gets one manual row and one Auto attempt — never duplicate buttons or duplicate
fallback requests. Auto resolves the chosen provenance's original `stream` route when the channel
is selected, and falls back to the other proven routes of the same channel — bounded by the
route count — only when that route has no supported choice or fails **ordinarily** (network, 404,
unreachable); a manual source row resolves only its own route, on press. The picked stream
keeps the provider's own ordering (an Auto-named choice first). Back from the player or the
channel never relaunches Auto, and the manual rows stay reachable whatever Auto found. Stream
responses stay ephemeral and same-origin rules apply unchanged.

### Authorization denials

The transport classifies an HTTP 401/403 from any add-on read as one opaque `AUTHORIZATION`
failure — only the reader's own safe status integer is consulted; no realm, header, message or
body from the source is read, kept or logged. On a stream route, a denial is a **terminal answer
for the Auto pass**: no alternate route of the channel is opened with a request a source just
refused, and the denial is surfaced to the viewer, never suppressed or retried away. The
user-confirmed manual rows stay reachable for an explicit choice, and ordinary unavailability
(network, 404) keeps the bounded fallback unchanged.

### Searching the combined list

The combined list's search field filters the session snapshot locally by channel name — no
request leaves the device — because a combined query cannot be answered by any single add-on and
fan-out would multiply requests. Sources that can only be searched are counted in the header's
partial status instead.

### Out of scope, permanently

- No writes to native channel data, M3U playlists, watch history or EPG storage.
- No new network surfaces beyond the existing add-on transport.
- No physical-device or live private-URL testing: all kernel tests are offline synthetic fixtures,
  and integration tests must stay synthetic too.

### Testing boundary

`AddonChannelDeduperTest` covers source scoping, broadcaster/name/same-source merges, variant
separation, conflicting keys, transitivity, determinism across input orders, provenance minimality,
type preservation and bounds with synthetic installs. `AddonCombinedChannelsTest` exercises the
collection seam with a synthetic multi-install source: three-manifest collection, verified
cross-install and within-install duplicates, variant and non-match separation, the `other` request
path, skip-ignoring and reordered pages, raw-page-length progress through mixed-type pages,
unusable pages that are not a completion, budgets and caps, per-route choice exposure, search-only
and failed sources (including a mixed install whose excluded catalogue keeps its status partial),
shared-before-unique catalogue ranking with interleaved first reads, cancellation and the deadline.
`AddonTransportTest` covers the opaque 401/403 authorization classification and the ordinary
404/network mapping through real OkHttp responses. `AddonsViewModelTest` covers the browsing seam:
windowing, local search, lazy Auto tuning with no per-row prefetch, the once-only tune with no
back relaunch, the bounded Auto fallback, the terminal Auto stop on an authorization denial with
manual rows still reachable, one try per repeated route, manual alternates after an Auto failure,
mid-session removal, empty partial lists and the TV-only gate. All of it stays offline and
synthetic.
