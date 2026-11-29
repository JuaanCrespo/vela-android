# Phase 3.a.5 — Collector sessions and data quality (offline) + UX-02

Implementation date: 2026-11-28.
Required HEAD and local origin/main: `2b26de7a16a2cd1f30cb1cbaacf7c7459cf747bb`.
Implementation only: no stage, commit or push.
Verdict: **PASS_3A5_COLLECTOR_SESSIONS_QUALITY_IMPLEMENTED** (see Validation).

**Superseded in part by 3.a.5-R1** (persisted evidence validation): finding E1 is
corrected, published ingestion and storage sources changed, and the current file list and
validation counts are those of that section.

**Independent audit** (last section): publication approval, findings, and corrections to
some statements below.

This phase builds the session and quality mechanism and exercises it with offline
inputs. It does **not** collect market data: nothing in the application constructs the
collector, there is no WebSocket, service, coroutine, timer or start at app launch,
and no Android database is opened.

## Entry review

**Not independent.** The review was performed by the same assistant session that
completed 3.a.4-R1, verified it and published it. It is not a second-reviewer audit.

Inspected `MarketDatasetStore.kt`, `MarketSql.kt`, `OfflineDatasetBatchIngestor.kt`,
`MinuteBarCanonicalizer.kt`, `DatasetIngestionModels.kt`, the parser, lexer, row codec,
schema, Android adapter and the 3.a.4 verification section. On a disposable clone of the
baseline, 322 tests passed: the 318 published market dataset tests, including the 34
H1/M1/L1 executions, and 4 new probes. H1, M1 and L1 remain resolved. No new CRITICAL
or HIGH finding.

| ID | Severity | Observation | Handling in 3.a.5 |
| --- | --- | --- | --- |
| E1 | MEDIUM | The published ingestor, given a cutoff earlier than a receipt's availability, stores that receipt without canonical validation. A deferred orphan update or contradictory original then makes later cutoffs for that minute fail closed. No corruption, no production caller. | **Not fixed** in the published ingestor by this implementation; the collector writer never defers, its cutoff being the maximum availability of remembered and new receipts. **Corrected afterwards by 3.a.5-R1.** |
| E2 | LOW | A redelivered, already superseded `u` is accepted by the published ingestion as a new correction (documented V1 contract: revisions may return to older values). | Stricter collector admission rule; see V3. |
| — | Known limit | Without supplied history, a redelivery or update of an earlier minute fails closed. | Unchanged; see durability. |

## Files

| Package | New production files |
| --- | --- |
| `core.marketdataset.collector` | CollectorModels, CollectorStateMachine, OfflineCollectorSession, OfflineMarketCollector |
| `core.marketdataset.quality` | DatasetQualityReport, SessionObservations, DatasetQualityEvaluator |
| `core.marketdataset.ingestion` | ValidatedEvidenceWriter, StoreBackedEvidenceWriter |
| `ui.dashboard` | VelaDataQualityPresentation, VelaDataQualitySection |

Modified production: `VelaStatusOverviewCard.kt` (one section call and comment),
`VelaStatusOverviewContent.kt` (UX-02 wording).

Modified tests, narrowly: `MarketDatasetIsolationTest` (allows the collector and quality
packages and one UI mapper that may read quality types only) and
`DatasetIngestionIsolationTest` (7 ingestion files instead of 5; the collector package
is the only consumer). No test was removed, renamed or skipped.

New tests: CollectorFixtures (helpers), CollectorStateMachineTest,
OfflineCollectorSessionTest, CollectorIngestionIntegrationTest,
CollectorRandomizedInvariantTest, CollectorIsolationTest, StoreBackedEvidenceWriterTest,
StoredRevisionCoverageRegressionTest, DatasetQualityEvaluatorTest, VelaDataQualityTest.

At implementation time: 25 code and test paths plus this report, with published domain,
parser, lexer, canonicalizer, ingestor and storage sources, build configuration and
dependencies unchanged. 3.a.5-R1 later changed published ingestion and storage sources.

## Session lifecycle

One transition table (`CollectorStateMachine`); any other pair is refused explicitly.
STOPPED and FAILED are final. IDLE means the collector has no session.

| From | Permitted events → state |
| --- | --- |
| IDLE | start → STARTING |
| STARTING | activate → COLLECTING; request stop → STOPPING; fail → FAILED |
| COLLECTING | connection lost / data problem → DEGRADED; request stop → STOPPING; fail → FAILED |
| DEGRADED | connection lost / data problem → DEGRADED; recover → COLLECTING; request stop → STOPPING; fail → FAILED |
| STOPPING | connection lost / data problem → STOPPING; complete stop → STOPPED; fail → FAILED |

- A session has a stable identity, explicit provider, feed, source class, asset class and
  1–32 authorized symbols, start, activation and end times, its own durable sequence,
  diagnostics, connection events and counters. All times are caller parameters.
- Input is accepted only in COLLECTING and DEGRADED; queued input is processed in those
  states and in STOPPING. `stop` is request + drain + complete.
- `fail` and `interrupt` end the session at once; queued input is recorded as discarded.
- Counters only increase. Every offered input is exactly one of committed, control,
  refused, overflow, discarded, outside collection or pending.
- One active session per collector instance, at most 64 sessions per instance. Start is
  refused for an active session, capacity, source mismatch, invalid scope, an identity
  already used by the instance or already persisted, or unavailable storage.
- Each session is its own object: callbacks on an ended session cannot touch a newer one.
- `recover` returns to COLLECTING; it records a connection recovery only if a connection
  loss was outstanding, and never removes a quality problem.

## Write authority boundary

```
collector ─► ValidatedEvidenceWriter ─► StoreBackedEvidenceWriter
                                        ─► OfflineDatasetBatchIngestor
                                           ─► MarketDatasetStore.append(batch, replay)
```

The capability accepts only wire text, session identity, first sequence, input ordinal and
receipt clocks. It has no parameter for a raw envelope, revision, batch or replay claim.
The collector package cannot name storage types, the ingestor or canonical revisions.
`CollectorIsolationTest` enforces this by source and reflection checks. The low-level
`append(batch)` keeps its published contract; other application code is kept away from it
only by the isolation tests.

One transport frame is one atomic operation. The writer remembers the bar evidence and
revisions it committed (at most 4096 bar receipts per writer instance, no eviction) and
supplies them as replay history. The ingestor and store remain the only authorities: the
writer's own checks can refuse a frame, never accept one they refused.

## Disposition of V1–V4

**V1 (direct append accepts unsupported revisions).** The collector cannot reach that path.
The store is unchanged.

**V2 (duplicates and late evidence).** Canonicalization V1 is unchanged and committed
revisions, fingerprints, lineage, `receivedAt` and `availableAt` are never rewritten.

| Case | Result |
| --- | --- |
| Same position and same envelope again | `IDENTICAL_RECEIPT_RETRY`: nothing written, not a new acknowledgement; ends the session because sequence ownership is broken |
| Same position, different envelope, or a sequence gap | `SESSION_SEQUENCE_CONFLICT`, ends the session |
| New receipt of equivalent content that sorts after the committed representative | Stored as raw evidence, `DUPLICATE_BAR`, no new revision |
| Late receipt that would change a committed revision | Refused, `LATE_EVIDENCE_WOULD_REWRITE_COMMITTED` |
| Tied receipt and availability from an earlier-sorting session | Refused, `AMBIGUOUS_CROSS_SESSION_ORDER` |
| Provider update with different values | New revision, `BAR_CORRECTION` |

Refused receipts are **not stored**. Storing them would require a new canonicalization
version that anchors committed revisions; that starts a separate revision chain and needs
its own design. It is not done here.

**V3 (redelivered originals and ordering).**

| Case | Result |
| --- | --- |
| `b A → u B → b A` | Refused, `ORIGINAL_REDELIVERED_AFTER_CORRECTION`; B stays current (also for another spelling of A) |
| `u B → u C → u B`, identical content | Refused, `SUPERSEDED_UPDATE_REDELIVERED` |
| Update returning to older values with different content | Accepted as a correction (published V1 behaviour) |
| Repeated current update | Stored as duplicate |
| `b` and `u` at equal availability, different values | Refused, `AMBIGUOUS_REVISION_ORDER` |
| Equal values, `u` sequenced before `b` | Refused, `UNRESOLVED_PARENT`; no order is invented |
| Update before any original | Refused, `UNRESOLVED_PARENT`; a later original is accepted |
| Update timed before a committed original | Refused, `UPDATE_ORDERED_BEFORE_ORIGINAL` |
| Contradictory originals | Refused, `CONTRADICTORY_PROVIDER_CONTENT` |

The superseded-content rule is a collector policy. It also refuses a genuine reversal that
is byte-for-byte identical to an earlier update, because the provider supplies no order to
tell them apart. A redelivery spelled differently is not detected as superseded.

**V4 (missing regression).** `StoredRevisionCoverageRegressionTest` appends a chained but
unsupported revision directly, then shows that ingestion omitting it or contradicting it is
refused with every table unchanged, also through the collector writer. Disabling only the
stored-revision coverage check in a disposable copy makes the omission and writer tests
fail (2 failures).

## Sequence ownership

- **Transport ordinal:** assigned to every offer, including refused ones. Diagnostics use it.
- **Durable sequence:** owned by the session, starts at 0. A frame receives tentative
  positions `next .. next+n-1`; `next` advances only after a committed acknowledgement
  whose positions match.
- Refused and control frames consume nothing. Their tentative positions were never
  accepted, so the next accepted frame uses them; accepted identities are never reused.
- After a refusal the writer re-reads the session high-water. If it moved or cannot be
  read, the result is `PERSISTENCE_UNCONFIRMED`, the session fails and quality is UNKNOWN.
  A busy database is the exception: the transaction was not granted, nothing was written.
- No automatic retry exists. Redelivery by the transport is a new input.

## Capacity, overflow and backpressure

Published ingestion limits are unchanged: 16384 characters and 128 elements per frame,
JSON depth and node bounds, 512 combined history and new receipts per operation.

| New collector bound (configuration may only lower it) | Value |
| --- | ---: |
| Queued frames / queued characters | 64 / 262144 |
| Recorded input and connection events per session | 4096 |
| Accepted receipts per session | 4096 |
| Sessions per collector instance | 64 |
| Authorized symbols per session | 32 |
| Remembered bar receipts per writer | 4096 |

`offer` never blocks and returns QUEUED, OVERFLOW, FRAME_TOO_LARGE, SESSION_CAPACITY or
NOT_COLLECTING. QUEUED is not an acknowledgement. Refused text is not retained, so the
caller must treat it as lost or redeliver it. Every refusal is counted, degrades quality
and, while collecting, moves the session to DEGRADED. When the event log is full, input is
refused, the number of unrecorded events is counted and exact input counts become unknown.
One termination event is always recorded.

A frame with any unusable element is refused whole: invalid element, unsupported provider
field, symbol outside scope, or control mixed with market data. Element-level salvage
would need element slicing in the lossless parser and is not implemented.

## Quality policy V1

`DatasetQualityReport` is a pure function of the session records and a cutoff. It holds
policy version, session identity, source, feed, asset class, symbols, start, activation and
end, cutoff, status, acknowledged evidence, observed input counts, per-symbol coverage,
typed issue counts and typed limitations. There is no percentage or score.

Status, first matching rule:

1. **UNKNOWN:** cutoff before the session start, or persistence unconfirmed.
2. **DEGRADED:** any degrading reason (refused input, overflow, unresolved revision,
   storage conflict, clock regression, connection loss, provider error, discard,
   interruption, failure).
3. **NO_DATA:** nothing accepted and nothing pending.
4. **PARTIAL:** pending input, session open at the cutoff, a symbol without bars, or a gap.
5. **COMPLETE_WITHIN_OBSERVED_SCOPE:** none of the above. It covers only the minutes between
   the first and last observed bar of each symbol and says nothing about provider
   completeness.

Out-of-order originals, late updates and duplicates are reported and do not degrade.

- **Persisted facts** (`persisted`) are what committed transactions acknowledged during the
  session; the report does not re-read the database. Null when unconfirmed.
- **In-memory observations** (`observed`) are input counts. Null when the log was truncated.
- Unknown is never reported as zero.
- Cutoff: records are filtered by availability time; later evidence cannot change an earlier
  report. Input discarded by a later termination appears as pending until that time.

## Gap classification

For each symbol, missing minutes between consecutive observed bars are counted
arithmetically. Nothing is filled and no price or volume is created.

| Cause | Meaning |
| --- | --- |
| REJECTED_INPUT_FOR_INTERVAL | A refused frame named a bar inside the range |
| UNIDENTIFIED_REJECTION_NEARBY | A refused frame without a readable bar arrived between the neighbouring receipts |
| OVERFLOW_NEARBY | Overflow or log truncation between the neighbouring receipts |
| CONNECTION_INTERRUPTION_NEARBY | A recorded connection loss overlaps that receipt window |
| UNEXPLAINED | None of these |

"Nearby" is coincidence in receipt time, not proven cause. There is no verified market
calendar: `marketClosed` is always null (unknown) and no market hours are assumed.
Minutes before the first and after the last observed bar are not assessed.

## Finality and learning safety

Bars stay PROVISIONAL or REVISED. No clock advance or report promotes a bar to FINAL.
Every report lists `FINALITY_NOT_ESTABLISHED` and `NO_TRADING_OR_TRAINING_AUTHORIZATION`;
non-real sources are also marked excluded from real-market learning. Nothing in this phase
grants trading or training permission.

## Quarantine and durability

Sessions, diagnostics, connection events, reports and writer history are **in memory only**.
Process death loses all of them; committed receipts and revisions remain in market schema
V1. After a restart a persisted session identity is refused, and a new writer cannot
continue earlier minutes: an update is `UNRESOLVED_PARENT` and a redelivered original is
`HISTORY_NOT_PROVABLE`. This offline boundary is safe without durability; **a live
collector must not be activated on it.**

Minimum design required before activation (proposed, not implemented):

1. A bounded read-only history query for one minute's receipts and revisions (SELECT only,
   no schema change), so a restarted writer can prove history.
2. A separate collector journal database with its own version: append-only sessions,
   events and quarantine entries (reason, safe fingerprint, size; no payload by default).
   Market schema V1 stays unchanged.
3. Reconciliation rule: the market database is the authority for what was committed; on
   start, unfinished sessions are closed as process death or unknown, checked against the
   high-water, and success is never inferred.

Moving these tables into the market database instead would be schema V2 with a migration
and needs explicit approval.

## UX-02 — Calidad de los datos

Cumulative target **10/100**. UX-01 (Estado de VELA, 5/100) is retained.

An expandable section inside the existing Home card. No new screen, route or Home
redesign, and no trading control.

- Collapsed: heading "Calidad de los datos", one status and one short explanation.
- Status is one of "Sin datos para evaluar", "Calidad todavía no evaluada",
  "Datos incompletos", "Se detectaron problemas" or "Datos evaluados"; the last only for a
  complete report, with the sentence that it does not confirm all market data is present.
- "Ver detalles" / "Ocultar detalles": data received, data refused, periods without
  information and the next safe step. Unknown counters read "No disponible".
- `VelaDataQualityPresentation` is a pure mapper from the report; `VelaDataQualitySection`
  holds one saveable boolean, a Material `TextButton` with a state description and a
  heading, with unrestricted text wrapping and no color-only meaning.
- **The app shows the unavailable state only.** The card passes no report because the
  collector is unwired. It opens no database and starts nothing.

Verified by host state tests, using reports produced by the real offline collector, and
source contract tests. **Not verified:** rendered layout, touch interaction, font scaling,
screen reader output or any device behaviour. No screenshot exists.

Retained future requirement, untouched in this phase: Settings keeps "Vinculación con
Alpaca" with secure credential management, connection state, explicit verification and the
Paper/Real distinction.

**UX-03 (proposal only, not started):** show when the displayed evaluation was made and
which assets it covers, taken from a real report; target 15/100.

## Known limitations for the independent audit

- E1 remained in the published ingestor at implementation time (corrected by 3.a.5-R1).
- A writer instance accepts at most 4096 bar receipts in its lifetime, and one minute at
  most 512. Live collection needs the durable history query above.
- The superseded-content rule can refuse a genuine identical reversal.
- Whole-frame refusal can lose valid bars that share a frame with an unsupported element.
  Full provider quote and trade objects remain unsupported in schema V1.
- Clock-regressed evidence is often refused and not stored.
- "Nearby" gap causes are coincidences; receipt clocks come from the caller.
- Confirmed market closure and the unobserved time before the first or after the last bar
  are not reported as classified intervals.
- No Android execution, live feed, load or performance measurement.

## Future Android validation (not run, not authorized)

The earlier 13-test Android R1 PASS predates the 3.a.4 replay queries and this phase and
does not cover them. A later, separately authorized run on the Runtime AVD, using only a
disposable test database, should cover:

1. The 3.a.4 coverage queries on device SQLite with text bindings: omitted head, omitted
   raw receipt, unsupported stored revision, future head, and full rollback.
2. Writer flows: commit, refused frame with unchanged high-water, correction across
   sessions, V2 and V3 refusals.
3. Session start against a persisted identity, close and reopen, and lock contention
   mapped to `STORAGE_BUSY`.
4. UX-02 rendered: collapsed and expanded, narrow screen, large font scale and TalkBack
   state announcement.

## Validation (3.a.5 implementation, before R1)

Offline host runs on the code as implemented, in the working tree (showcase files present).
Code and test SHA-256 values recorded before the runs still match afterwards; only this
report changed.

| Run | Suites | Tests | Failures | Errors | Skipped | Exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 143 | 2661 | 0 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 143 | 2661 | 0 | 0 | 0 | 0 |
| Targeted Debug | 20 | 382 | 0 | 0 | 0 | 0 |
| Targeted Release | 20 | 382 | 0 | 0 | 0 | 0 |

2661 = 2499 published + 162 new. All 2499 published test case names are present in both
variants.

| Targeted group (same totals in both variants) | Tests |
| --- | ---: |
| Collector sessions | 73 |
| Quality | 48 |
| Ingestion (142 published + 26 new) | 168 |
| Storage regression | 74 |
| UX-01 | 4 |
| UX-02 | 15 |
| **Total** | **382** |
| of which V1–V4 (isolation, writer, stored-revision regression) | 34 |

The randomized test runs 40 seeded sessions of 30 frames over disposable databases and
checks after each frame that stored revisions equal a canonical replay of all stored
evidence, that refused frames write nothing and that durable sequences stay contiguous.

**Mutation checks** (disposable clone; one change at a time, restored afterwards):

| Disabled or broken rule | Failing tests |
| --- | ---: |
| Stored-revision coverage check (V4) | 2 |
| Collector imports the storage package (V1) | 1 |
| Superseded-content admission rule (V3) | 3 |
| Writer defers evidence with an earlier cutoff (E1) | 2 |
| High-water confirmation after a refusal | 2 |

Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**.

| Lint | Exit | Errors | Warnings | Information | Added | Removed |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| lintDebug | 1 | 1 | 15 | 1 | 0 | 0 |
| lintRelease | 1 | 1 | 15 | 1 | 0 | 0 |

**Global lint is NOT green.** The error is the known NewApi at `core/Symbols.kt:40`.
Findings were compared by ID, severity, message and location with the final 3.a.4 lint of
the same published code in this tree; the fifteenth warning belongs to the untracked
showcase. No suppression was added. `git diff --check` passes, and untracked phase files
have no trailing whitespace or missing final newline.

During development, one new isolation test failed on compiler-generated metadata and was
corrected. The first full validation run was stopped before completing, after a review fix
in the writer; its partial output is not used.

**State:** HEAD and the local `origin/main` ref are
`2b26de7a16a2cd1f30cb1cbaacf7c7459cf747bb` (no fetch). Staging is empty; nothing was
committed or pushed. The three showcase files and `.claude/settings.json` match their
recorded SHA-256 values. Domain and storage sources, market schema V1, Room v9, exported
schemas and build files have no diff. No emulator, device, installation, broker call,
stream, network ingestion, ML training or installed database access occurred.

Evidence: `C:\Android\audits\phase-3a5-implementation-20261128`.

Verdict: **PASS_3A5_COLLECTOR_SESSIONS_QUALITY_IMPLEMENTED** (implementation and host
validation; not publication approval). **UX_UI_CUMULATIVE=10/100.**

NEXT: independent audit and controlled publication of 3.a.5. 3.a.6, UX-03, live collection
and Android execution are not started. (An audit request received in the implementation
session ended with BLOCKED_INDEPENDENT_AUDITOR_REQUIRED; nothing was audited or published.)

## 3.a.5-R1 — Persisted Evidence Validation Remediation

Date: 2026-11-28. Authorized scoped remediation by the implementer. **This is not an
independent approval.** No stage, commit or push.

### Original reproduction

Disposable file-backed JDBC databases, on the pre-R1 sources (published ingestor and
store unchanged), direct ingestion API:

| Scenario | Submitted | Stored by the old code | Later covering ingestion |
| --- | --- | --- | --- |
| A. Update without original, cutoff 60 | `u` available 120 | 1 receipt, 0 revisions, session registered, high-water 0 | Always `REVISION_PARENT_UNRESOLVED` |
| B. Contradictory bar, cutoff 60 | `b` at 60, other `b` at 120 | 2 receipts, 1 revision, high-water 1 | `PROVIDER_CONTENT_CONTRADICTION` |
| C. Mixed batch, cutoff 60 | quote, `b`, contradictory `b` at 120 | 3 receipts, 1 revision, high-water 2 | `PROVIDER_CONTENT_CONTRADICTION` |
| D. No receipt later than its cutoff | `b` at 60; duplicate `b` at 200; then `u` at 100 with cutoff 100 | 3 receipts, 2 revisions, high-water 2 | `PROVIDER_CONTENT_CONTRADICTION` |

- **Lexical and domain validation** applied even to later receipts: availability before
  receipt, invalid OHLC and unsupported fields were refused with nothing stored.
- **Canonical history validation** did not: orphan and contradictory bars were stored when
  later than the cutoff. A later quote was stored too.
- A seeded run of the old code with arbitrary cutoffs left 50 of 120 databases with stored
  evidence that no longer replayed.
- Storage integrity (`verifyIntegrity`) reported every one of these databases as valid.

### Root cause

1. The canonicalizer excludes evidence later than the cutoff before every canonical check,
   which is correct for historical evaluation, but the ingestor then appended **all**
   submitted receipts together with only the visible revisions.
2. The store checked coverage of visible evidence and refused new evidence behind a later
   **revision**, but not behind a later **receipt without a revision** (scenario D). That
   second path needs no receipt later than its cutoff, so a rule on submitted receipts
   alone would not have closed the defect.

### New write contract

Validated writes: `OfflineDatasetBatchIngestor.ingest` and
`MarketDatasetStore.append(batch, replay)`.

*Correction (3.a.6, audit finding M2):* only the ingestor derives and validates canonical
history. The replay overload enforces the cutoff and persisted coverage of what it is
given; it does not verify that the supplied revisions follow from valid evidence.

1. **Every submitted receipt must be available at or before the cutoff.** Otherwise the
   whole batch is refused with `EVIDENCE_AFTER_CUTOFF`. The ingestor refuses before any
   storage access, with one diagnostic per later receipt. The store enforces the same inside
   its transaction, also for proposed revisions. Equality is accepted; one nanosecond later
   is not.
2. **A new minute bar receipt is refused when its minute already has a stored revision or
   bar receipt available after the cutoff** (`HISTORY_INCOMPLETE`, reported as
   `HISTORY_INCOMPLETE_OR_STALE`). The receipt half of this rule is new and closes
   scenario D. It goes beyond the literal rule requested for R1 and is part of it.

Nothing moves the cutoff, changes a timestamp, drops part of a batch or repairs data. A
refusal writes no receipt, revision, lineage, session registration or high-water.

Resulting property: after any validated commit, every stored bar receipt of each minute
that received a new bar receipt was available at that cutoff, so it was part of the
validated replay.

**Not covered, unchanged:** the one-argument `append(batch)` keeps its published low-level
semantics and validates no canonical history.

### Historical replay and retries

The canonicalizer is unchanged and still excludes evidence unavailable at its cutoff.
Supplied history may include later stored receipts; they are deferred, not required.

| Operation | Result |
| --- | --- |
| New evidence at a covering cutoff | Validated and stored |
| Identical retry whose receipts are all visible | Idempotent, including a historical retry behind later committed evidence |
| Identical retry that carries a receipt later than the cutoff, including one stored earlier by the old behaviour | Refused, `EVIDENCE_AFTER_CUTOFF`; resubmit with a covering cutoff |
| New evidence behind a stored later revision or bar receipt | Refused, `HISTORY_INCOMPLETE_OR_STALE` |
| Historical retry whose visible history changed | Refused as before (3.a.4 contract) |

**Superseded behaviour.** 3.a.4 deliberately stored receipts later than the cutoff and
deferred them. That write behaviour ends here. The 3.a.4 report and its results remain a
correct record of what was published then.

`MarketStorageError` and `DatasetIngestionReason` each gain `EVIDENCE_AFTER_CUTOFF`. The
collector maps it to a typed session-ending refusal; its writer never triggers it. When
evidence stored by another writer or by the old behaviour is later than a collector write,
the collector reports `HISTORY_NOT_PROVABLE` and counts nothing as stored.

### Datasets written by the old behaviour

Rows are never rewritten, deleted or repaired, and nothing claims they are valid history.

| Stored state | What happens now |
| --- | --- |
| Orphan or contradictory later bar | A replay that includes it reports the same typed reason and the receipt position and fingerprint every time; omitting it is `HISTORY_INCOMPLETE_OR_STALE`. The affected minute stays blocked at covering cutoffs |
| New bar evidence at an earlier cutoff | Refused as stale |
| Valid deferred correction | An explicit replay at a covering cutoff appends only the missing revision; receipts, high-water and earlier revisions are unchanged |
| Later quote or trade | Does not block bars |

Test-only fixtures reproduce this state through the low-level append. A probe confirmed
that they leave rows identical to those written by the pre-R1 ingestor (scenarios A, B and
C: 4, 8 and 9 rows).

**Limit:** there is no dataset-wide scan. `verifyIntegrity` judges rows and chains only, and
no query lists affected minutes. **Gate for 3.a.6:** a historical reader must validate the
stored evidence at its cutoff before treating revisions as complete.

### Files

| Change | Files |
| --- | --- |
| Published production | OfflineDatasetBatchIngestor, DatasetIngestionModels, MarketDatasetStore, MarketSql |
| 3.a.5 production | StoreBackedEvidenceWriter, ValidatedEvidenceWriter, DatasetQualityReport, OfflineCollectorSession (new reason and mapping) |
| New tests | FutureCutoffEvidenceTest, LegacyDeferredEvidenceTest, IngestionCutoffRandomizedTest, LegacyDeferredFixtures (helper) |

The phase now has 35 code and test paths plus this report: 36 files, 10 of them
modifications of published files and 26 new.

### Modified existing tests

| Test | Change and reason |
| --- | --- |
| Published, `OfflineDatasetBatchIngestorTest`: later correction does not leak into earlier cutoff and raw is retained | Asserted the deferred write. Now asserts the refusal, then a validated write, a historical retry that excludes the later revision, and retention of the raw receipt |
| Published, `DatasetIngestionRemediationTest`: deferred persisted update cannot be omitted | Setup now builds the old state with the fixture; its assertions are unchanged |
| Published, same file: nanosecond historical cutoff retries | Now asserts refusal one nanosecond early, then submits the original alone; the no-lookahead assertions are unchanged |
| 3.a.5, `StoreBackedEvidenceWriterTest` | The test that documented E1 is replaced by one asserting the refusal (one renamed case) |
| 3.a.5, collector integration and randomized tests | Two tests and one assertion added |
| 3.a.5, session and quality parameterized tests | Unchanged source; one more case each from the new enum value |

All 2499 published test case names remain. No assertion about historical visibility was
removed.

### New regressions

- `FutureCutoffEvidenceTest`: orphan and contradictory later bars, mixed batch, one
  diagnostic per later receipt, quotes and trades, equality and one nanosecond, same and
  cross session, historical evaluation and idempotent retries, stale evidence behind a
  revision and behind a duplicate, consistent evidence at a covering cutoff, the storage
  rule, close and reopen.
- `LegacyDeferredEvidenceTest`: the cases in the table above, including reopen.
- `IngestionCutoffRandomizedTest`: 80 seeded databases with arbitrary cutoffs; after each
  operation a refusal wrote nothing and a commit leaves stored evidence equal to its replay.
- Collector: later evidence from another writer, and old deferred evidence, with session
  counters and quality counts.

During development the randomized test missed its own coverage threshold twice for the
stale path; no invariant failed. The generator was changed to exercise that path and the
threshold was kept.

### Mutation checks

Disposable clone, one mutation at a time, sources restored and compared afterwards.

| Disabled or broken rule | Failing tests |
| --- | ---: |
| Ingestor cutoff guard | 11 |
| Storage cutoff guard | 1 |
| Both cutoff guards | 19 |
| Later stored receipt check | 7 |
| Stored-revision coverage (V4) | 2 |
| Collector imports storage (V1) | 1 |
| Superseded-content rule (V3) | 3 |
| Writer defers evidence (E1) | 1 |
| High-water confirmation | 2 |

The writer-deferral mutation now fails only its directed test: storage also refuses the
resulting stale write, so the randomized invariants still hold.

### R1 validation

Offline host runs on the final R1 code, in the working tree (showcase files present). Code
and test SHA-256 values recorded before the runs still match; only this report changed.

| Run | Suites | Tests | Failures | Errors | Skipped | Exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 146 | 2689 | 0 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 146 | 2689 | 0 | 0 | 0 | 0 |
| Targeted Debug | 23 | 410 | 0 | 0 | 0 | 0 |
| Targeted Release | 23 | 410 | 0 | 0 | 0 | 0 |

2689 = 2661 before R1 + 28. All 2499 published case names are present in both variants.
Against the pre-R1 run, only the replaced E1 test is gone; case numbers shift in two
parameterized tests because of the new enum values.

| Targeted group (same in both variants) | Before R1 | After R1 |
| --- | ---: | ---: |
| Collector | 73 | 76 |
| Quality | 48 | 49 |
| Ingestion, including canonicalization | 168 | 192 |
| Storage | 74 | 74 |
| UX-01 | 4 | 4 |
| UX-02 | 15 | 15 |
| **Total** | **382** | **410** |
| of which V1–V4 | 34 | 34 |

Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**.

lintDebug and lintRelease each exit 1 with 1 error, 15 warnings and 1 information item;
0 added and 0 removed against the final 3.a.4 lint of the published code in this tree.
**Global lint is NOT green** (NewApi at `core/Symbols.kt:40`; the fifteenth warning belongs
to the untracked showcase). No suppression was added. `git diff --check` passes.

**Unchanged:** market schema V1 (7 tables, 7 indexes, 16 triggers, fingerprint
`a539bc2a020922419c27ae782d8c4bd43f02af4c642b1930dd8c59bc0bea6e47`, equal before and
after), `MarketDatasetSchema`, row codec, Android adapter, domain, parser, lexer,
canonicalizer, Room v9, exported schemas and build files. UX-01 and UX-02 sources are
unchanged; **UX/UI stays at 10/100.** HEAD and the local `origin/main` ref are the required
baseline (no fetch), staging is empty, and the showcase files and `.claude/settings.json`
keep their SHA-256 values. No emulator, device, installation, broker call, stream, network
ingestion, training or installed database access occurred.

The new storage query ran on host JDBC SQLite only. It must be added to the future Android
validation, together with the later-than-cutoff and stale-evidence cases above.

Evidence: `C:\Android\audits\phase-3a5-r1-remediation-20261128` (probes, observations
before and after, mutation results, validation reports and the pre-R1 source snapshot).

Verdict: **PASS_3A5_R1_PERSISTED_EVIDENCE_REMEDIATION_IMPLEMENTED** (implementation and
host validation by the implementer; not independent approval).

NEXT: independent audit and controlled publication of 3.a.5 including R1, in a genuinely
new conversation. 3.a.6, UX-03, real collection and Android execution are not started.

## Independent audit of 3.a.5 including R1 (2026-11-28)

**Independence:** performed in a new assistant conversation that took no part in the
3.a.5, UX-02 or R1 work. It is not a human review.

Decision: **READY_3A5_R1_TO_PUBLISH**. No CRITICAL or HIGH finding. The 36 phase files
matched the R1 evidence hashes at audit entry; only this report changed afterwards. No
production or test source was changed by the audit.

### Fresh validation (offline host)

Disposable checkout of the published baseline plus exactly the 36 phase files, without the
showcase files, assistant settings or local configuration. Runs were sequential.

| Run | Suites | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 146 | 2689 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 146 | 2689 | 0 | 0 | 0 |
| Targeted Debug and Release (each) | 23 | 410 | 0 | 0 | 0 |
| Published baseline, Debug and Release (each) | 134 | 2499 | 0 | 0 | 0 |

All 2499 baseline case names are present in both variants; 190 cases are new. Targeted
groups: collector 76, quality 49, ingestion 192, storage 74, UX-01 4, UX-02 15.

Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**. lintDebug and
lintRelease give the same findings on the clean baseline and the clean candidate: 1 error,
14 warnings, 1 information item, 0 added, 0 removed, no new suppression. **Global lint is
NOT green** (NewApi at `core/Symbols.kt:40`). `git diff --check` passes.

### Original defect and cutoff guards

On the published baseline, disposable databases reproduced: a later orphan update, a later
contradictory bar, the same inside a mixed batch and a later quote were all stored, and so
was a correction placed behind a later stored duplicate. In the bar cases the affected
minute then refused covering ingestion although `verifyIntegrity` reported the database
valid. Lexical and domain refusals worked. With the candidate, each of those writes is
refused and writes nothing.

| Seeded check | Baseline | Candidate |
| --- | ---: | ---: |
| R1 probe repeated, 120 databases: unreplayable | 50 | 0 |
| Audit generator, 400 databases, seeds 500000–500399: violating | 274 | 0 |

The audit generator made 7200 operations and 1658 commits on the candidate, with no
partial write on refusal and no commit holding a later receipt; it also required stored
revisions to equal the replay at every stored availability. With the later-stored-receipt
check removed, 131 of its databases violated; with replay verification removed, 135.

**Both guards are approved.** The first is enforced before storage and again inside the
transaction, for receipts and revisions; equality is accepted and one nanosecond later is
refused. The extension (later stored bar receipt) is necessary, runs inside the same
immediate transaction, and matches provider, feed, source class, asset class, both symbols
and event time without filtering by session or version. Other symbols, minutes, feeds and
classifications were not refused. The narrower 3.a.4 write contract is accepted: a
submitted receipt later than the cutoff is refused even when already stored.

Also exercised: a writer committing between evaluation and append, a contender during the
check (`SQL_BUSY`), four threaded writers, injected query and insert failures, a commit
under a reader lock, and reopen. 48000 random collector operations held single active
session, terminal immutability, input accounting and the report-to-UI invariants.

### Findings V1–V4 and mutations

| Finding | Audit disposition |
| --- | --- |
| V1 | Resolved for the collector. The low-level storage path keeps limited guarantees (M2) |
| V2 | Accepted: refusals are deterministic, bounded, typed and not counted as stored |
| V3 | Accepted as a conservative collector policy; see M1 for an order it does not cover |
| V4 | Resolved: removing the stored-revision check fails 2 tests |

All nine reported mutations were repeated and gave the same failure counts (ingestor guard
11, storage guard 1, both 19, later receipt 7, V4 2, V1 1, V3 3, writer deferral 1,
high-water 2). Additional ones: both later checks 9, revision half of the first guard 1,
visible receipt coverage 7, replay verification 23, unconfirmed-as-unknown 5, reopened
terminal state 4, later-revision check alone 0 (L4). Sources were restored byte for byte.

### Findings

| ID | Severity | Location, reproduction and impact | Disposition |
| --- | --- | --- | --- |
| M1 | MEDIUM | `verifyReplay` compares stored evidence with the cutoff, the writer raises the cutoff to cover history, and the session detects regression on `receivedAt` only. After `b`@60, `u`@120 and a duplicate `u`@200, a new `u`@150 or @170 with other values is committed: the view as of 170 changes, the duplicate becomes a later revision and is the head again. With receipt clocks 150, 150 the report is `COMPLETE_WITHIN_OBSERVED_SCOPE` with no issue. The published 3.a.4 ingestor accepts the same writes. No stored row or time changes, stored evidence still replays at every cutoff, and no evidence beyond a cutoff is used, but an availability cutoff alone does not give a stable snapshot | Not blocking: declared availability is the documented ordering authority and predecessor ordering is enforced. Required before live collection: enforce or flag non-decreasing availability. Required in 3.a.6: see below |
| M2 | MEDIUM | Both `append` overloads accept evidence that is not canonically valid. Two contradictory bars with no revision commit through `append(batch, replay)` at a covering cutoff; that minute then fails replay. The R1 text calls this overload a validated write: it validates the cutoff and coverage only. Its "resulting property" holds through the ingestor | Published low-level contract, unchanged; the ingestor is the only production caller. Collected evidence must go through the ingestor |
| M3 | MEDIUM | No semantic integrity sweep. Legacy deferred evidence passes `verifyIntegrity` and can block a minute. The block is not absolute: further evidence declaring an earlier availability can make the history consistent. No application code opens the market database, so the app created no such data | Documented limit. Mandatory in 3.a.6 |
| L1 | LOW | `OfflineCollectorSession.rejected` keeps at most `maxAcceptedReceipts` refused bar slots and drops the rest without a limitation flag; the gap cause then reads unidentified or unexplained. Reproduced with a limit of 3 (default 4096). Counts and status stay exact | Follow-up: flag the truncation |
| L2 | LOW | A report with a cutoff before the session start is UNKNOWN yet carries zero counts, and the UI says storage could not be confirmed next to "0 envíos". The app passes no report | Fix before UX-03 displays reports |
| L3 | LOW | `StoreBackedEvidenceWriter.write` answers `IDENTICAL_RECEIPT_RETRY` even when the retry inserted a missing revision. Needs receipts stored without revisions; session start refuses persisted identities | Follow-up: check inserted revisions |
| L4 | LOW | No test fails when only the later-revision check is removed. It differs from the receipt check only for revisions appended at low level, where an audit probe shows it is still needed | Follow-up: add the regression |
| L5 | LOW | `IngestionCutoffRandomizedTest` detects removed storage checks only through its coverage threshold, never through its invariant. Directed tests do detect them | Follow-up: generate conflicting values behind later duplicates |

Informational:

- A stale refusal can surface as `REVISION_CONFLICT` (`STORAGE_REJECTED`) instead of
  `HISTORY_INCOMPLETE_OR_STALE`, for example when history is omitted.
- The two development runs below the coverage threshold (7 and 6 stale refusals) are under
  the current threshold of 10. The earlier test source was not archived.
- "No silent truncation" and "unknown is never zero" hold except for L1 and L2.
- "Vinculación con Alpaca" is a future requirement; no such label exists in the sources.

### Android, UX and invariants

The new SQL was reviewed as source only: bound text arguments compared with integer
columns, nanosecond comparison on two columns, `LIMIT 1`, cursors closed by the adapter,
checks inside the non-exclusive transaction, failures rolled back. **It has not run on
Android.** The future validation list must add both later-than-cutoff queries, the two
refusals, and a commit that fails with a busy database.

UX-01 and UX-02 were verified at source and state level, not rendered. The app shows
"Calidad todavía no evaluada". **UX_UI_CUMULATIVE=10/100.**

Market schema V1 is unchanged (7 tables, 7 indexes, 16 triggers, fingerprint `a539bc2a…`),
Room stays v9, and there is no migration or build change. No emulator, device,
installation, broker call, stream, training or installed database access occurred.

### Requirements carried to 3.a.6 (plan only, not started)

Read-only dataset repository; semantic integrity sweep with legacy invalid-evidence
detection; deterministic replay clock; `availableAt` filtering; reproducible queries.
Snapshot selection must pin per-session high-water as well as the availability cutoff and
replay the pinned evidence. By source reading, `DatasetSnapshotSpec.includes(bar)` alone
can admit a revision created later from an earlier receipt without its predecessor.
UX-03 (beginner-friendly historical data browsing) targets 15/100.

Evidence: `C:\Android\audits\phase-3a5-r1-independent-audit-20261128`.

Verdict: **PASS_3A5_R1_INDEPENDENT_AUDIT_PUBLISHED**, effective when the commit containing
this section is on `origin/main`.
