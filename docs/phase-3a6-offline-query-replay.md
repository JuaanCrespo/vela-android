# Phase 3.a.6 — Offline query, semantic integrity and deterministic replay + UX-03

Implementation date: 2026-11-28.
Required HEAD and local origin/main: `718bd7957425d4d805614face8fd6ca71eeada39`.
Implementation only: no stage, commit or push.
Verdict: **PASS_3A6_OFFLINE_QUERY_REPLAY_IMPLEMENTED** (host validation; see Validation).
Independent audit (2026-11-28): **BLOCKED_3A6_PUBLICATION**.
Independent audit of 3.a.6 with R1 (2026-11-28): **BLOCKED_3A6_R1_PUBLICATION**.
Remediation 3.a.6-R2 (2026-11-28): first **BLOCKED_3A6_R2_REMEDIATION** on N7; after the
owner's scope decision on N7, **PASS_3A6_R2_REMEDIATION_IMPLEMENTED** (not independently
audited). **N7 = ACCEPTED_V1_LIMITATION_PENDING_RUNTIME_READINESS**: not fixed. Read
*N7: owner decision, V1 integrity scope and resolution gate* before relying on `CLEAN`.
Independent audit of 3.a.6 with R1 and R2 (2026-11-28/29): **BLOCKED_3A6_R2_PUBLICATION**.
Remediation 3.a.6-R3 (2026-11-29): see *3.a.6-R3* at the end, which states its verdict (not
independently audited). Remediations are recorded at the end of this report. Sections before
them describe the implementation as first audited; where a note marked **R1**, **R2** or
**R3**, or a remediation section, differs, the latest remediation applies.

Final independent audit of 3.a.6 with R1, R2 and R3 (2026-11-29):
**READY_3A6_R3_TO_PUBLISH**. Read the last section: it records findings and limits that the
sections before it do not state.

This phase reads stored market evidence. It does **not** collect it, and nothing in the
application opens a dataset: there is no Android read adapter, no wired reader, no network
call and no background work. A verified read says that stored evidence is consistent with
itself. It says nothing about whether the provider data is complete, and it grants no
training or trading permission. No claim of continuous (24/7) operation is made.

**V1 integrity scope (N7).** `CLEAN`, a complete capture, a reloaded snapshot and any
"verified" wording in this report, in source comments or in UX-03 establish only the
structural and semantic guarantees that Market Dataset V1 makes verifiable. **They do not
establish that stored receipt or availability times are historically authentic.** V1 receipt
fingerprints do not protect `receivedAt` and `availableAt` against external tampering with the
database.

## Files

| Package | New production files |
| --- | --- |
| `core.marketdataset.storage` | MarketDatasetReader |
| `core.marketdataset.history` | HistoryModels, MarketHistoryRepository, MarketSnapshot, MinuteGroupVerifier, SnapshotHistory, MarketReplayClock, SemanticIntegritySweep, MarketHistorySummary |
| `ui.dashboard` | VelaMarketHistoryPresentation, VelaMarketHistorySection |

Modified production:

| File | Change |
| --- | --- |
| `collector/CollectorModels` | Refused-slot limit, reconciliation disposition and counter, truncation flag (M1, L1, L3) |
| `collector/OfflineCollectorSession`, `collector/OfflineMarketCollector` | Availability watermark across the collector's sessions; reconciliation ends a session (M1, L1, L3) |
| `ingestion/ValidatedEvidenceWriter`, `ingestion/StoreBackedEvidenceWriter` | `AVAILABILITY_CLOCK_REGRESSION`; `StateChanged` result (M1, L3) |
| `quality/DatasetQualityEvaluator`, `DatasetQualityReport`, `SessionObservations` | Quality policy V2 (M1, L1, L2) |
| `storage/MarketDatasetStore`, `storage/MarketSql` | Comments only (M2) |
| `ui/dashboard/VelaDataQualityPresentation`, `VelaStatusOverviewContent` | Wording for a report before the session start (L2) |
| `ui/dashboard/VelaDashboardSections` | One UX-03 section in Market; the column now pads for the keyboard |

`docs/phase-3a5-collector-sessions-quality.md` gained a three-line correction (M2). Domain
types, parser, lexer, canonicalizer, ingestor, row codec, schema, Android adapter, build
files and dependencies are unchanged.

New tests: `history/` (MarketHistoryFixtures helpers, MarketHistoryRepositoryTest,
MarketSnapshotTest, MarketReplayTest, SemanticIntegritySweepTest,
MarketHistoryRandomizedTest, MarketHistoryIsolationTest),
LaterRevisionGuardRegressionTest, CollectorTimingAndTruncationTest, VelaMarketHistoryTest.

48 code, test and documentation paths in total.

## Read-only repository

Layers: `MarketSqlReadSource` / `MarketSqlReadConnection` (query and read transaction
only) → `MarketDatasetReader` (open, verify, typed reads) → `MarketHistoryRepository`,
`SemanticIntegritySweep`.

| Guarantee | Enforced by | Scope |
| --- | --- | --- |
| No write, schema or repair method in the API; no caller SQL | Types and architecture tests | All callers |
| Every statement in the reader is a bounded `SELECT` or read-only `PRAGMA` | Source test | The reader file |
| A missing database is `MISSING` and is never created | `exists()` is asked before `connect()` | The contract; each adapter must honor it |
| SQLite itself refuses writes | The connection's open flags | **Host JDBC test adapter only.** No Android adapter exists |

Opening verifies schema, metadata, format, version, fingerprint and dataset identity, and
every later read repeats that verification inside its own read transaction. A view stops
working when its transaction ends.

Outcomes are distinct types: `Complete`, `Partial` (with an exact continuation cursor),
`CapacityExceeded`, `InvalidSnapshot`, `IntegrityFailure` and `Unavailable` with a reason
(missing, incompatible, busy, failure, closed, empty dataset, no committed evidence, no
matching evidence, out of scope, mixed eligibility, unsupported version, invalid
request). An empty list never stands for a failure.

**R3:** as audited, and still after R1 and R2, `barHistory` could answer an empty or an
outdated `Complete` page over damaged evidence, so this sentence did not hold. See
*Historical completeness* under *3.a.6-R3*.

## Historical query semantics

| Read | Bound by | Notes |
| --- | --- | --- |
| `identity`, `sessions`, `instruments`, `storedRange` | Current stored state | **Not pinned**; they may change between calls |
| `receipts(spec)` | Specification, including session high-water | Ordered by session, then sequence |
| `barHistory(spec)` | The same | Reconstructed from raw evidence per instrument and minute; does not compare stored revisions |
| `capture(request)` | One read transaction | Selects and verifies a snapshot |
| `load(snapshot)` | The snapshot's pinned sessions | Proves both digests again |

A receipt belongs to a result when all of these hold: its source and instrument are in
scope, its sequence is at or below that session's high-water, its event time is in the
half-open range, and `availableAt <= cutoff` (to the nanosecond). A bar belongs only when
its whole interval is inside the range. `DatasetSnapshotSpec` makes the high-water
mandatory, so there is no cutoff-only historical read.

Cursors are bound to the query that produced them and are refused elsewhere. A page ends at
its limit or after 2048 scanned rows, and then reports `Partial`.

**R1:** as audited, session and instrument cursors were accepted by another dataset. Every
repository cursor now belongs to its reader, and listing cursors expire when the dataset
changes.

**R2:** stored text is read as its exact bytes, and a row that cannot be read exactly never
positions a page. See *Strict decoding* below.

## Snapshot selection

`capture` takes sources, optional instruments, event range, availability cutoff and the
schema, parser, canonicalization and quality-policy versions. In one transaction it:

1. reads every session row; one unreadable session anywhere refuses the capture;
2. for each session of a requested source, requires the committed prefix `0..high-water`
   to be intact with nothing beyond it, and records the high-water. Sessions without
   receipts are listed as empty and stay excluded;
3. selects the receipts inside the bounds; omitted instruments are discovered from them;
4. refuses a mix of real-provider candidates and excluded sources;
5. replays every selected minute from raw evidence;
6. requires the stored revisions inside the bounds to be exactly that replay.

Any finding returns `IntegrityFailure` and **no snapshot**. There is no partial snapshot:
one bad minute refuses the whole request. A narrower range or instrument set, or an earlier
cutoff, can still succeed.

**R2:** steps 2 and 3 changed. Capture now reads every committed receipt of **every** stored
session, of any source and at any time, before it filters; see *Snapshot completeness* below.
A narrower range or instrument set therefore no longer avoids a damaged row.

A snapshot reports `REAL_PROVIDER_CANDIDATE` or `EXCLUDED_FROM_REAL_LEARNING`, so
synthetic or unverified evidence never shares a snapshot with real candidates.
`trainingAuthorized` is always false.

## Snapshot identity and digests

| Identity | Covers |
| --- | --- |
| `spec.specFingerprint` | The bounds: dataset, versions, sources, instruments, session high-water, range, cutoff |
| `rawEvidenceDigest` | Dataset id and the canonical envelope text of every selected receipt, in (session, sequence) order |
| `canonicalDigest` | Dataset id, schema and canonicalization versions, and every reconstructed revision in a fixed order |
| `manifestFingerprint` | All of the above plus schema fingerprint, session set, empty sessions and counts |

Equal specifications over different datasets give different digests. `load` reads only the
pinned session prefixes and ignores stored revisions, so later sessions, higher
high-water, new instruments or sources, and revisions written later from older evidence
cannot change the result. A mismatch is `InvalidSnapshot`, never a silent replacement.

The published `DatasetSnapshotSpec.includes(bar)` is necessary but **not sufficient**: a
test shows it accepting a later revision that the snapshot correctly excludes.

The manifest lives in memory. It is not persisted or parsed, so a snapshot cannot be
rebuilt after the process ends, and it is a content identity, not a signature.

**Reproduction of the 3.a.5 M1 sequence.** After `b`@60, `u`@120 and a duplicate `u`@200,
a later write declaring availability 150 or 170 changes the stored chain to
`2, 3, 2.5, 3`. The earlier snapshot reloads with the same digests, the same bars and the
same view as of 170. A new capture sees the new chain under different digests. These writes
go through the published ingestor, which still accepts them.

## Deterministic replay

Positions are availability instants. A record is visible when
`availableAt <= min(position, cutoff)`, whatever its event time. Evidence order is
availability, receipt time, session, sequence.

| Operation | Behavior |
| --- | --- |
| `advanceTo` | Forward or equal; backwards is refused (`BACKWARDS_REQUIRES_SEEK`) |
| `advanceBy(seconds, nanos)` | Positive intervals only; overflow is refused |
| `seek`, `restart` | Any direction; moving back reports nothing as newly visible |
| `state` | Rebuilt from the evidence visible at the position |

The clock stores only a position: no timer, thread or device time. Point-in-time reads
(`evidenceAsOf`, `revisionsAsOf`, `minuteAsOf`, `barAsOf`, `seriesAsOf`, `availableAsOf`)
derive every answer from visible evidence. `barAsOf` returns null when nothing is visible,
whether or not something arrives later, and `seriesAsOf` reports `Partial` only when more
*visible* bars remain.

## Complete dataset integrity sweep

`SemanticIntegritySweep` covers the whole dataset in bounded steps, each in one read
transaction:

| Phase | Judges |
| --- | --- |
| STRUCTURE | SQLite integrity and foreign key checks (first 16 problems of each) |
| SESSIONS | Session identity and prefix against high-water |
| RECEIPTS | Every receipt: rehydration, session source, versions, provider id conflicts |
| MINUTES | Every bar minute: replay of all its evidence, compared with the stored chain |
| REVISIONS | Every stored chain: versions, interval, logical identity, orphaned chains |

* **Boundary:** the row counts of six evidence tables, taken at start and compared in each
  step. Evidence rows cannot be updated or deleted, and a high-water mark advances only
  with a new receipt, so equal counts mean the same evidence. Added rows end the sweep as
  `BOUNDARY_CHANGED`; the dataset must be quiet. **R2 note:** this rests on the append-only
  triggers. It says nothing about rows altered from outside before the sweep started (N7).
* **R1:** the boundary also holds SQLite's data version, only the sweep that issued a state
  continues it, the structure phase checks storage classes, and no group is passed over.
* **R2:** text that does not read back as its exact bytes is never judged as another value.
  See *Sweep guarantees* below.
* **Progress:** immutable `SweepState` with phase, cursor and counts; at most
  `unitsPerStep` units (default 256, maximum 1000).
* **Findings:** at most 200 retained, with an exact total and a truncation indicator. They
  carry identifiers, fingerprints and times, never prices or payloads.
* **Status:** only `CLEAN` passes. `EMPTY` (no receipt and no revision), `FINDINGS`,
  `INCOMPLETE` (some part could not be judged; takes precedence over findings),
  `BOUNDARY_CHANGED` and `IN_PROGRESS` are not passes.

A minute with more than 512 receipts, or a chain with more than 512 revisions, is reported
and leaves the sweep `INCOMPLETE`. Nothing is deleted, repaired or rewritten.

| Category | Reasons |
| --- | --- |
| Stored structure | SQLITE_STRUCTURE, FOREIGN_KEY, SESSION_IDENTITY, SESSION_PREFIX, CORRUPT_RECEIPT, SOURCE_MISMATCH |
| Raw evidence cannot be canonicalized | PROVIDER_ID_CONFLICT, ORPHAN_UPDATE, CONTRADICTORY_ORIGINAL, AMBIGUOUS_ORDER, INVALID_BAR_TIME, INVALID_BAR_EVIDENCE |
| Stored revisions differ from the replay | MISSING_REVISION, DEFERRED_EVIDENCE, UNSUPPORTED_REVISION, ORPHAN_REVISION, REVISION_CHAIN, PARENT_FINGERPRINT, LINEAGE_MISMATCH, VALUES_UNSUPPORTED, CORRUPT_REVISION |
| Cannot be judged | UNSUPPORTED_VERSION, UNSUPPORTED_SOURCE, EVIDENCE_CAPACITY, UNVERIFIABLE_REVISION |

When evidence cannot be replayed, stored revisions are compared with its longest
replayable prefix; revisions beyond it are `UNVERIFIABLE_REVISION`, not judged wrong.

## Legacy evidence detection

Test-only fixtures write, through the low-level path, what earlier published code could
store. In each case structural verification can report the database valid.

| Fixture | Finding | Capture that includes it |
| --- | --- | --- |
| Future orphan update | ORPHAN_UPDATE | Refused |
| Contradictory future original | CONTRADICTORY_ORIGINAL | Refused; an earlier cutoff succeeds |
| The same inside a mixed batch | CONTRADICTORY_ORIGINAL on the invalid receipt | Refused |
| Correction behind a later duplicate | CONTRADICTORY_ORIGINAL | Refused; a cutoff before that duplicate succeeds |
| Valid correction without its revision | MISSING_REVISION, DEFERRED_EVIDENCE | Refused; an earlier cutoff succeeds |
| Unsupported revision appended directly | UNSUPPORTED_REVISION | Refused; an earlier cutoff succeeds |

The application has no repair. A snapshot whose cutoff includes the offending evidence
stays refused unless further evidence makes the history consistent (3.a.5 audit, M3). No
application code writes the market database, so the app has created no such data.

## Disposition of the 3.a.5 audit findings

| ID | Disposition | What remains |
| --- | --- | --- |
| M1 | **Partly resolved.** New evidence with an earlier availability than the collector or writer has already seen is refused (`AVAILABILITY_CLOCK_REGRESSION`) and reported; equality is allowed; older event times are ordinary out-of-order data; no time is rewritten. Snapshots are immune through high-water pinning | The guarantee is per collector and per writer instance, in memory. Another writer, process or restart, or direct ingestion, can still place earlier availability. Gate before live collection |
| M2 | **Documented.** Both `append` overloads state what they check and do not check; only the ingestor derives and validates canonical history. Architecture tests keep collector, writer and history off the low-level path | The storage contract is unchanged |
| M3 | **Resolved offline.** Semantic sweep and snapshot verification | Not run on Android; no repair; cost unmeasured |
| L1 | **Resolved.** Dropped refused minutes set `rejectedBarDetailTruncated`, a limitation and the gap cause `REJECTION_DETAIL_TRUNCATED`; no range is then called unexplained. Tested below, at and above the limit and at earlier cutoffs | Detail stays bounded |
| L2 | **Resolved.** A cutoff before the session start is `UNKNOWN` with null persisted and observed counts, no coverage, and its own wording; counts show "No disponible". Known zeros remain zeros | — |
| L3 | **Resolved.** Only a write that inserted nothing is `IDENTICAL_RECEIPT_RETRY`. Anything else that was not the requested write is `StateChanged`: the session records `RECONCILIATION_REQUIRED`, ends, and its report cannot confirm what is stored | Reconciliation is manual |
| L4 | **Resolved.** A directed regression fails when only the later-revision check is removed | — |
| L5 | **Resolved.** The randomized test writes conflicting values behind later duplicates, so a removed receipt guard breaks its invariant; one coverage threshold added, none lowered | — |

**R1** supersedes the M1 row and the paragraph below: the audit found that the refusals were
missing from quality reports, and only committed evidence now advances the watermark.

Consequence of M1: **every** offered input advances the session's availability clock,
including refused and overflowed input. One far-future availability therefore blocks later
input from that collector.

## Versioning

| Item | Version | Change |
| --- | --- | --- |
| Quality policy | **2** (**R1: 3**, **R2: 4**) | New rejection, truncation indicator, unknown counts before the session start |
| Snapshot digests and manifest | v1 | New |
| Dataset schema, parser, canonicalization | 1 | Unchanged; any other value is refused or reported |
| Market schema | V1 | 7 tables, 7 indexes, 16 triggers, fingerprint `a539bc2a…` unchanged |
| Operational Room database | v9 | Unchanged; no migration |

## Capacity and memory limits

Limits can be lowered, never raised.

| Limit | Value | On excess |
| --- | ---: | --- |
| Sessions per read or snapshot | 1024 | `CapacityExceeded(SESSIONS)` |
| Instruments per snapshot | 64 | `CapacityExceeded(INSTRUMENTS)` |
| Receipts per snapshot | 20000 | `CapacityExceeded(SNAPSHOT_RECEIPTS)` |
| Receipts per minute | 512 | Capacity result; sweep `INCOMPLETE` |
| Stored revisions or lineage rows per minute or revision | 512 | Capacity result or finding |
| Page size / rows scanned per page | 500 / 2048 | `Partial` |
| Retained findings | 200 | Exact total kept |
| Rows per reader query | 1024 | Refused request |

A snapshot holds its receipts and bars in memory. Point-in-time reads replay on demand:
`state`, `revisionsAsOf` and `availableAsOf` replay every minute each time. Memory and time
on a device are **unmeasured**. A sweep compares table counts at each step, so its total
cost grows faster than the row count; this is also unmeasured. A capture holds a read
transaction while it works.

**R2:** capture now reads every committed receipt in the dataset, so its time grows with the
whole dataset, not with the request. This is unmeasured. Stored text longer than 65536 bytes
is not loaded.

## UX-03 — Historial de mercado

One card in the existing Market screen, above the advanced diagnostics button. No new
destination.

* Title "Historial de mercado" and "Consultá la información que VELA tiene almacenada."
* "Primer dato disponible", "Último dato disponible", "Período histórico".
* Fields "Desde" and "Hasta" with the hint "AAAA-MM-DD, en horario UTC", and one button,
  "Consultar historial".

**Date policy:** inclusive calendar dates read as UTC days, from `from` 00:00:00Z up to,
not including, the day after `to`. The device time zone is never read. Strict AAAA-MM-DD,
2000-01-01 to 2099-12-31, at most 366 days; impossible dates are rejected.

**State in the application:** no reader is wired. The card shows "Historial no evaluado",
every value reads "No disponible", the button is disabled with its reason, and there is no
query callback. Composing the screen opens, creates, queries and starts nothing.

The mapping for real results is tested with outcomes from the real repository over
disposable databases:

| Outcome | Status shown |
| --- | --- |
| Not asked, failed, or too large | Historial no evaluado |
| Nothing stored for the period | Sin datos disponibles |
| Minutes missing between first and last record | Información incompleta (states that VELA does not know whether the market was closed) |
| Stored information contradicts itself | Se detectaron inconsistencias (counts unavailable) |
| Verified, no internal gap | Historial consultado (states that this does not confirm complete market data) |

Results show the queried period, the available range, observed one-minute records, missing
information and the consistency review. The available range and the period result come
from two separate reads. Missing minutes are counted only between each instrument's first
and last record. Test or unverified sources are labelled as excluded
from real learning, and every result states that it enables neither trading nor training.

**UX_UI_CUMULATIVE=15/100** against the phase's acceptance list, which allows a disabled
action while no safe reader is wired. **Missing:** a wired reader, any real result in the
app, and any rendered, device or screen-reader check. The UI tests are host state and
source tests.

## Validation (offline host)

Fresh sequential runs on the working tree, which includes the three untracked showcase
files. All 48 paths except this report were hashed before the runs.

| Run | Suites | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 155 | 2818 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 155 | 2818 | 0 | 0 | 0 |
| Targeted Debug and Release (each) | 39 | 641 | 0 | 0 | 0 |

Targeted counts: history 78, collector 91, quality 54, ingestion 197, storage 74, domain
102, UX-01 4, UX-02 17, UX-03 24.

Against the published 2689: net +129. Every baseline case is present in both variants; 15
parameterized cases changed only their index number because enum values were added. No test
was removed or skipped.

### Changed test contracts

| Test file | Change and reason |
| --- | --- |
| MarketStorageIsolationTest, CollectorIsolationTest | 6 storage files instead of 5 |
| MarketDatasetIsolationTest | Allows the history package; the two UI mappers may name only their own result types |
| DatasetIngestionIsolationTest | History may consume the canonicalizer |
| CollectorFixtures | Input accounting includes reconciliation; fake writer can report a state change |
| OfflineCollectorSessionTest | The receipt-clock regression case now keeps availability non-decreasing |
| CollectorIngestionIntegrationTest | The late-rewrite refusal is reached with equal availability and an earlier receipt time; an availability regression is now expected, and receipt regressions go from 2 to 1 |
| CollectorRandomizedInvariantTest | Generates repeated and regressed availability and tie resends; also requires the new refusal to occur |
| StoreBackedEvidenceWriterTest | Earlier-availability cases now expect `AVAILABILITY_CLOCK_REGRESSION`; the older refusals are kept through equal availability. New M1 and L3 cases |
| IngestionCutoffRandomizedTest | L5 generator and threshold |
| DatasetQualityEvaluatorTest | Policy 2, new field, new L1, L2, M1 and reconciliation cases |
| VelaDataQualityTest | Clock case keeps availability constant; new regression and pre-start cases |

Randomized coverage (identical in Debug and Release): collector 412 commits including 95
late-rewrite and 66 availability refusals; history 40 seeds, 1040 commits, 229 snapshots,
195 writes behind existing evidence, 1757 checked positions; cutoff 303 commits, 156
later, 164 stale and 497 replay refusals, 97 conflicting writes behind later evidence.

### Mutation checks

18 mutations, one at a time, in a disposable clean checkout. Each ran only the relevant
test groups, so these runs do not replace the full suites. All 18 were detected by test
assertions (no compile failure), and the sources were restored byte for byte.

| Required check | Mutation | Failing tests |
| --- | --- | ---: |
| Snapshot high-water ignored | High-water ignored in selection and bounds | 6 |
| New session admitted into an old snapshot | `load` admits newer sessions | 3 |
| `availableAt` filtering removed | Point-in-time filter | 7 |
| | Query and membership filter | 5 |
| Semantic verification bypassed | Stored revision comparison | 10 |
| | Replay findings ignored | 9 |
| Availability regression ignored | Collector and writer | 14 |
| | Writer only | 6 |
| | Session only | 3 |
| Unknown counts become zero | Report before the session start | 2 |
| Truncation hidden | Refused-detail flag | 3 |
| Later-revision guard removed | Store guard | 1 |

| Additional check | Failing tests |
| --- | ---: |
| Later-receipt guard removed, randomized test only; fails on its replay invariant (L5) | 1 |
| Identical retry reported although a revision was inserted (L3) | 1 |
| Sweep boundary ignored | 1 |
| Unverified sweep reported as judged | 7 |
| Mixed learning eligibility allowed | 1 |
| Raw digest not verified on load | 2 |

### Safety, lint and static checks

* Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**.
* lintDebug and lintRelease on a clean checkout (published baseline plus exactly the phase
  paths): 1 error, 14 warnings, 1 information item; 0 added and 0 removed against the
  published reports. In the working tree the untracked showcase adds one warning
  (`ModifierParameter`, `VelaShowcaseComponents.kt:161`). No new suppression.
  **Global lint is NOT green**: `NewApi` at `core/Symbols.kt:40` remains.
* `git diff --check` passes; new files have no trailing whitespace or CR and end with a
  newline.

Not run: emulator, device, installation, instrumentation, broker request, stream, live
collector, Paper submission, model training, legacy import. No installed database or
Windows database was accessed.

Evidence: `C:\Android\audits\phase-3a6-implementation-20261128`.

## Limitations

* No Android read adapter and no wired reader. Physical read-only access is proven only for
  the host test adapter.
* The new SQL has **never run on Android**.
* Snapshot manifests, sweep state and quality observations are not persisted.
* `storedRange`, `instruments` and `sessions` are current values, not pinned.
* A capture with discovered instruments does not see stored revisions of an instrument that
  has no receipt in bounds; the sweep does.
* A capture ignores stored revisions of other schema or canonicalization versions; the
  sweep reports them.
* A sweep needs a quiet dataset and restarts from zero after any append or process death.
* Verification proves self-consistency of stored evidence, not provider completeness, market
  calendar, finality, or suitability for learning or trading.
* It does not prove that stored receipt or availability times are authentic (N7).

## Unresolved requirements before real collection

1. Availability monotonicity across writers, processes and restarts, or a single-writer
   guarantee.
2. Durable session recovery.
3. Durable diagnostics and quality observations.
4. Scalable historical context: writer history, canonicalizer and snapshot limits.
5. An Android read-only adapter and a safe application reader.
6. Android validation (below).
7. Measured memory and time for capture, replay and sweep on a device.
8. A decision on how stored findings are handled, since there is no repair.
9. **Mandatory gate, added by R2 (N7):** full-envelope integrity with protected timestamps,
   resolved before real market collection **and** before any dataset is used for model
   training. See *N7: owner decision, V1 integrity scope and resolution gate*.

## Future Android validation (not run, not authorized)

* 3.a.4 replay queries and 3.a.5 guards: both later-than-cutoff queries, both refusals and
  a commit that fails with a busy database.
* 3.a.6 reads: row-value comparisons, `pragma_foreign_key_check`, bound text compared
  after `CAST`, nanosecond ranges, cursor closing.
* A read-only open that cannot create or modify the file, including journal sidecar files.
* Capture consistency under a concurrent writer, in the journal mode actually used.
* A complete sweep, `BOUNDARY_CHANGED`, rollback and `SQL_BUSY`.
* Rendering and accessibility of UX-01, UX-02 and UX-03, including narrow screens, large
  text and the keyboard.

## Independent audit of 3.a.6 (2026-11-28)

Performed in a new assistant conversation before the remediation below. Decision:
**BLOCKED_3A6_PUBLICATION**. This verdict stands as history; nothing here approves the
remediation. Evidence and reproductions:
`C:\Android\audits\phase-3a6-independent-audit-20261128`.

| ID | Severity | Finding |
| --- | --- | --- |
| B1 | HIGH | Refused input was missing from quality reports; a report could read healthy while data was lost |
| B2 | MEDIUM | A sweep state continued on another dataset ended CLEAN |
| B3 | LOW | A session with an invalid identifier swept CLEAN |
| B4 | LOW | A stored revision group could be skipped, ending CLEAN |
| N1 | LOW | Session and instrument cursors were accepted by another dataset |

It also recorded N2 (capture does not check provider identity conflicts among non-bar
receipts) and informational items, which this remediation did not change.

## 3.a.6-R1 — Quality Clock and Semantic Integrity Remediation

Date: 2026-11-28. Baseline `718bd7957425d4d805614face8fd6ca71eeada39`. No stage, commit or
push. Verdict: **PASS_3A6_R1_REMEDIATION_IMPLEMENTED** (host validation).
**Not independently audited.** It was implemented in the same assistant conversation that
performed the audit above, so that conversation cannot audit it.

### B1: original reproduction

A delivery is accepted at 60; one delivery is stamped ten minutes ahead (720); the clock is
corrected; deliveries at 180 to 360 are refused (`AVAILABILITY_CLOCK_REGRESSION`); the
session stops at 400. The audited code dated each refused delivery at the earlier watermark,
so every report before 720 read `COMPLETE_WITHIN_OBSERVED_SCOPE`, "Datos evaluados" and
zero rejections. A far future claim on a refused or unreadable delivery also moved that
watermark, so nothing later was accepted although nothing had been stored.

| Report after the remediation | Result |
| --- | --- |
| Current | DEGRADED; 6 received, 4 rejected; "Se detectaron problemas" |
| Historical, 180 to 719 | DEGRADED; counts "No disponible"; accounting declared unavailable |
| Historical, 100 | PARTIAL; what had been observed by then |
| Historical, 720 or later | DEGRADED; exact counts |

Ten reproductions written against the audited API failed on the unfixed code for these
reasons and for B2, B3, B4 and N1, and pass now.

### Times and order

| Term | Meaning | Used for |
| --- | --- | --- |
| `eventTime` | Market event time | Canonical history; out-of-order notes |
| `receivedAt` | Declared receipt time | Receipt clock flags; one of a delivery's declared times |
| `availableAt` | Declared evidence availability | Committed watermark; evidence visible at a cutoff; replay |
| Position | Causal order assigned by the session, never read from a clock | Boundaries and causal order |
| Observation boundary | One session up to one position | Reproducible reports |

No observation time is read or synthesized: the session has no clock. Declared times are
kept exactly as given, and diagnostics now carry both. Replay and snapshots are unchanged
and do not use positions.

### Watermarks

| Watermark | Advances when | Effect |
| --- | --- | --- |
| Session committed availability, carried to later sessions of the collector | A frame commits, or storage changes unasked (`StateChanged`) | Earlier availability is refused, judged when the frame is processed |
| Writer availability (unchanged) | A commit or a state change | The same, per writer |
| Receipt clock | Any offered input that does not go back | Flags `CLOCK_REGRESSION`; refuses nothing |

Offered, refused, overflowed, unreadable, before-activation and after-stop input never
moves a committed watermark.

### Current and historical reports

* `currentQualityReport(boundary)` — the operational report. Every observation up to the
  boundary counts, whatever times it claims; `cutoff` is null. Present status must use this.
* `qualityReport(cutoff, boundary)` — the boundary as of a claimed time.
  * Accepted or pending input belongs from the later of its two declared times. A refused
    delivery, or one that reported a provider error, also belongs from the earlier one.
  * Whatever was observed before something claiming a time at or before the cutoff is
    included.
  * If anything included claims a time after the cutoff, exact accounting is impossible:
    DEGRADED, null `persisted` and `observed`, no coverage,
    `HISTORICAL_ACCOUNTING_UNAVAILABLE`. Detected issues are still listed.
  * A cutoff before the session start stays UNKNOWN.
* Both default to a boundary captured at the call. The same boundary and cutoff always
  reproduce a report; **a cutoff alone does not**, because later input may claim earlier
  times. A report records its boundary position.
* A boundary of another session is evaluated as nothing: UNKNOWN,
  `UNKNOWN_OBSERVATION_BOUNDARY`.
* `OBSERVATION_ORDER_INCONSISTENT` (degrades): claimed times step back along causal order
  beyond the regressions already counted, or a cutoff cannot be reconstructed.

### Far future timestamps and recovery

| Case | Behavior |
| --- | --- |
| Never stored (unreadable, refused, before activation) | Moves no watermark; later valid input commits; shown by the current report |
| Committed, structurally valid | **Fails closed**: earlier availability is refused by this collector and writer; shown by the current report |
| Recovery | A new writer and collector accept other minutes; the affected minute stays closed by the storage guard; no stored time is rewritten |

**R3:** *Recovery* in this table describes only what a new writer happens to accept. It is
not a recovery procedure: nothing is reconciled (see 3.a.6-R2).

No trusted time admission policy is implemented: it needs a trusted observation clock and a
tolerance chosen by the owner, and neither was chosen here. Every report carries
`TIME_CLAIMS_NOT_VERIFIED`. Live collection must not be wired until admission and recovery
are designed.

### Quality policy and UX-02

Policy **V3**: causal order, current and historical reports, the earlier-time rule and
order inconsistency. V2 results are not reproduced by this code; each report states its
policy version. A snapshot still records whatever policy label its caller supplies.

UX-02 shows a current report with refusals as "Se detectaron problemas" with the real
counts; a historical report without exact accounting as "Se detectaron problemas", "Las
horas no coinciden: no se puede saber qué había pasado en ese momento." and "No
disponible"; a foreign boundary as "Calidad todavía no evaluada". The application still
passes no report. UX-01 and UX-03 are unchanged; this adds no UX increment.

### B2, B3 and B4: a strict CLEAN

* **B2** — a `SweepState` records its dataset and the swept state (row counts and SQLite
  data version) and is accepted only by the sweep instance that issued it, by identity.
  Another dataset, a copy with the same identity, a new reader, a second sweep on the same
  reader, an assembled or altered state and a foreign finished state are all refused
  (`INVALID_REQUEST`). A schema change ends in `DATASET_INCOMPATIBLE`; content replaced in
  place through SQLite ends in `BOUNDARY_CHANGED`. There is no durable resume.
* **B3** — every session identifier is validated, including its storage class; the sweep
  reports `SESSION_IDENTITY` and is INCOMPLETE. Capture also refuses a non-text identifier.
* **B4** — the structure phase counts values of the wrong storage class in the six evidence
  tables (at most 16 per table) and the sweep is INCOMPLETE. Traversals resume from the
  stored values of a row, so a malformed value can neither repeat a page nor hide what
  follows. Found while remediating: with one unit per step, the audited sweep never ended
  on the malformed group. No group is passed over: one that cannot be read or decoded is
  reported and unverified.

### Cursor isolation

| Read | Bound to |
| --- | --- |
| `sessions`, `instruments` | Reader and dataset state; refused after any change, restart the listing |
| `receipts`, `barHistory` | Reader and specification; continue across later writes |
| `evidenceAsOf`, `seriesAsOf` | Snapshot content, position and query; a reload of the same snapshot continues |
| `SemanticIntegritySweep.step` | The issuing sweep |

Each is tested. `MarketReadView` keyset parameters are plain values, not continuation
tokens; the new traversal reads are internal.

### Changed existing tests

| Test | Change and reason |
| --- | --- |
| DatasetQualityEvaluatorTest, no evidence | Policy version 2 → 3 |
| CollectorIngestionIntegrationTest, duplicate and redelivered input | The last delivery declares receipt 150 and availability 110 (was 155 and 120): 120 now equals the committed watermark, which refused input no longer raises. Report assertions unchanged |
| CollectorIngestionIntegrationTest, historical cutoff | Equality asserted at the captured boundary, content equality at later ones |
| CollectorTimingAndTruncationTest, "M1 a regressed frame does not change reports at earlier cutoffs" | Renamed to "M1 a regressed frame never changes a report captured at an earlier boundary". The captured report is unchanged; a new report at 150 now shows the refusal that declared 120 instead of omitting it |
| CollectorTimingAndTruncationTest, L1 truncation after the cutoff | Asserted at the captured boundary, plus content equality |

New tests (54 cases): QualityClockRemediationTest 23, QualityClockRandomizedTest 1,
CursorIsolationTest 6, SweepRemediationTest 19, VelaDataQualityTest 3,
CollectorTimingAndTruncationTest 1, and one new `QualityReason` parameter case.

### Production files changed by R1

`collector/CollectorModels`, `OfflineCollectorSession`, `OfflineMarketCollector`;
`quality/DatasetQualityEvaluator`, `DatasetQualityReport`, `SessionObservations`;
`history/HistoryModels`, `MarketHistoryRepository`, `SemanticIntegritySweep`;
`storage/MarketDatasetReader`; `ui/dashboard/VelaDataQualityPresentation`,
`VelaStatusOverviewContent`. No new production file. The phase is now 52 paths.

### Validation (offline host)

Disposable checkout of the baseline plus exactly the phase paths; no showcase files,
assistant settings or local configuration. All paths except this report were hashed first.

| Run | Suites | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 159 | 2872 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 159 | 2872 | 0 | 0 | 0 |
| Targeted Debug and Release (each) | 43 | 695 | 0 | 0 | 0 |
| Remediation classes, Debug and Release (each) | 5 | 64 | 0 | 0 | 0 |

Targeted counts: history 103, collector 116, quality 55, ingestion 197, storage 74, domain
102, UX-01 4, UX-02 20, UX-03 24. Of the 2818 earlier cases only the renamed one has no
case of the same name; all 2689 published cases are present.

Randomized coverage, identical in both variants: clock 300 seeds, 1850 refusals, 17460
historical reports (4700 without exact accounting), 1475 captured boundaries; collector
419 commits; history 1757 checked positions; cutoff 303 commits.

The independent audit's probes were run against the remediated code: 17 ran and 5 failed,
exactly those asserting the audited defects (P1, P2, P3, P6, P7). The other 12 passed,
including its randomized snapshot and replay probe with the same 448 snapshots and 17920
positions.

**Mutations:** 29, one at a time in a disposable checkout, all detected by failing tests and
restored byte for byte. Each ran the relevant test groups only.

| Mutation | Failing | Mutation | Failing |
| --- | ---: | --- | ---: |
| Refusals re-dated to the watermark | 12 | High-water ignored | 7 |
| Observation boundary ignored | 6 | New session in an old snapshot | 4 |
| Current report cut at a time | 14 | Point-in-time filter removed | 7 |
| Offered input moves the watermark | 33 | Query availability filter removed | 5 |
| Sweep ownership removed | 3 | Replay boundary exclusive | 3 |
| Invalid session accepted | 4 | Semantic comparison bypassed | 12 |
| Malformed group skipped | 5 | Replay findings ignored | 12 |
| Storage class check removed | 2 | Sweep boundary ignored | 3 |
| Cursor reader binding removed | 2 | Unverified sweep reported as judged | 17 |
| Listing cursor boundary ignored | 1 | Unknown counts as zero | 4 |
| Sweep data version ignored | 1 | Truncation hidden | 3 |
| Earlier declared time ignored | 5 | Later-revision guard removed | 1 |
| Causal order ignored | 3 | Later-receipt guard, randomized only | 1 |
| Contradiction not declared | 7 | Availability regression ignored | 26 |
| Unrecorded input dated late | 1 | | |

Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**. lintDebug and
lintRelease give the same findings as the published baseline: 1 error, 14 warnings, 1
information item; 0 added, 0 removed, no new suppression. **Global lint is NOT green**
(`NewApi`, `core/Symbols.kt:40`). `git diff --check` passes. Market schema V1 and its
fingerprint are unchanged (7 tables, 7 indexes, 16 triggers), Room stays v9, and there is
no migration, repair or build change.

Evidence: `C:\Android\audits\phase-3a6-r1-remediation-20261128`.

### Remaining limitations

* No trusted clock or admission policy. A committed far future availability closes its
  collector and writer to earlier evidence, and its minute permanently.
* Ordering across writers, processes and restarts is unresolved.
* An unconfirmed write moves neither watermark; the session ends with UNKNOWN quality, and
  later ordering rests on the writer and the storage guards. **R2:** this was wrong. Neither
  enforces order across minutes, so later writes could be accepted (audit finding B5).
  Superseded by 3.a.6-R2 below.
* A far future **receipt** time, even on refused input, flags later receipts as clock
  regressions for the rest of that session.
* A historical report leaves out input whose every declared time is after the cutoff unless
  something observed later claims an earlier time. Only the current report is complete.
* A lifecycle or connection time earlier than the declared availability of input observed
  before it is reported as inconsistent, even if the clocks differ only by processing lag.
* Reports, boundaries, cursors and sweep states live in memory.
* A sweep judges what its own connection reads. A file swapped under an open connection, or
  bytes changed outside SQLite, are outside what the data version detects.
* The new SQL (`pragma_data_version`, `pragma_table_info`, row-value subqueries) has run
  only on the host. **Nothing has run on Android**, and there is no Android read adapter.
* Unchanged audit items: N2; capture accepts any quality policy label; `load` accepts
  manifest fields storage cannot contradict; the stored range is not bounded by a cutoff;
  the UX-03 date error is not attached to a field.
* All requirements before real collection listed above remain.

Published UX/UI stays **10/100**; the unpublished candidate is **15/100**.

NEXT: one new independent audit of 3.a.6 including R1, in a new conversation, and
controlled publication only if it passes. 3.a.7, UX-04 and live collection are not started.

## Independent audit of 3.a.6 + R1 (2026-11-28)

Performed in a new assistant conversation, separate from the work it audited. It is an AI
review, not a human certification. Decision: **BLOCKED_3A6_R1_PUBLICATION**. This verdict
stands as history, as does BLOCKED_3A6_PUBLICATION above. Nothing was staged, committed or
pushed. Report and probes: `C:\Android\audits\phase-3a6-r1-independent-audit-20261128`.

| ID | Severity | Finding |
| --- | --- | --- |
| B5 | HIGH | After a write of unknown outcome, the same collector and writer accepted evidence their own rule refuses, and the next session could read healthy. Introduced by R1 |
| B6 | MEDIUM | A session identifier stored as invalid UTF-8 swept CLEAN; capture could return a complete snapshot that omitted a session; the session listing repeated or skipped rows |
| N3 | LOW | A provider error that did not fit a full log was recorded as lost from its later declared time |
| N4 | LOW | `barHistory` did not end over 256 or more receipts of a minute whose sequence was a blob |
| N5 | LOW | No test failed when only the sweep's unreadable revision group report was removed |
| N6 | LOW | Capture selected with SQL range filters, so an altered or mistyped time column could leave a receipt out of a complete snapshot |
| N7 | INFO | No stored fingerprint covers a receipt's receipt or availability time |

## 3.a.6-R2 — Unconfirmed Persistence Safety and Strict Identity Validation

Date: 2026-11-28. Baseline `718bd7957425d4d805614face8fd6ca71eeada39`. Owner authorized a
scoped remediation. No stage, commit or push.

First verdict: **BLOCKED_3A6_R2_REMEDIATION**, on one blocker, N7. Altering the availability
time of a stored quote still swept CLEAN, and a new capture then returned a complete snapshot
that left the quote out at the cutoffs where it was available. The gate for this remediation
required every false CLEAN or false complete snapshot to be resolved before PASS, and
resolving this one needs a new schema or fingerprint version, which was not authorized. That
verdict stands as history.

Final verdict, after the owner's scope decision on N7 below:
**PASS_3A6_R2_REMEDIATION_IMPLEMENTED**. B5, B6, N3, N4, N5 and N6 are implemented and pass
host validation. **N7 = ACCEPTED_V1_LIMITATION_PENDING_RUNTIME_READINESS**; it is not fixed.
**Not independently audited.** It was implemented in the same assistant conversation that
performed the audit above, so that conversation cannot audit it.

### N7: owner decision, V1 integrity scope and resolution gate

**Decision (owner, 2026-11-28).** N7 is accepted as a temporary, documented limitation of
Market Dataset V1, **for offline development only**. No schema migration is authorized in this
phase. This clarifies the scope of the guarantees; it does not declare N7 fixed. No other
integrity, snapshot, replay or persistence guarantee is weakened, and no production or test
source changed with this decision.

**What `CLEAN` establishes.** Only the structural and semantic guarantees verifiable under
V1: that what is stored reads back as its exact bytes, matches the content fingerprints and
constraints that exist, and that the stored revisions are the replay of the stored evidence.
**It does not establish historical timestamp authenticity.** The same bound applies to a
complete capture, to replay and point-in-time reads, which are relative to the **stored**
times, and to UX-03 wording about a consistency review.

**What is not protected.** The V1 receipt fingerprints do not cover `receivedAt` or
`availableAt`, so they do not protect them against external database tampering (removed
triggers or an edited file). Measured on disposable databases, five alterations per receipt
kind (two availability seconds changes, availability nanoseconds, receipt seconds and receipt
nanoseconds), each keeping availability at or after receipt:

| Receipt altered | Sweep | `verifyIntegrity` | New capture | Snapshot captured before |
| --- | --- | --- | --- | --- |
| Original bar, referenced by a revision | FINDINGS or INCOMPLETE | invalid | Integrity failure | Refused |
| Correcting update, referenced by a revision | FINDINGS | invalid | Integrity failure | Refused |
| Repeated update that created no revision | **CLEAN** | **valid** | **Complete** | Refused |
| Quote | **CLEAN** | **valid** | **Complete** | Refused |
| Trade | **CLEAN** | **valid** | **Complete** | Refused |

So N7 is wider than the quote case in the audit: it covers **every receipt that no stored
revision references**. A referenced receipt is caught because its revision also records both
times; that is not authentication, and rows rewritten consistently with their fingerprints
would not be contradicted by anything stored, because the fingerprints are not signatures
(follows from the design; not measured). An availability time moved earlier would let a replay
show evidence before it was really available, which matters for any later learning.

**Pinned snapshots (requirement preserved).** A snapshot captured earlier must keep detecting
modifications that affect its pinned evidence: its raw digest covers the whole envelope,
including both times. All 25 alterations above were refused on reload. Limits: it speaks only
for the evidence inside its bounds, and the manifest lives in memory, so after the process
ends no pinned reference remains.

**Evidence kept.** The test `N7 deferred an altered availability time is not detected by the
sweep but a pinned snapshot refuses it` stays in `StrictIdentityTest` and pins the current
behaviour, so closing N7 is a visible change. The measurement probe and its output are in
`C:\Android\audits\phase-3a6-r2-n7-acceptance-20261128`; the probe is not part of the phase.

**Source comments.** No source comment or screen text claims timestamp authenticity: the
fingerprint and the snapshot manifest are documented as content identities, not signatures,
and quality reports carry `TIME_CLAIMS_NOT_VERIFIED`. The comments "judged and nothing was
found" on `CLEAN` and "cannot be fully verified yields no snapshot" on `capture` are to be
read within the V1 scope above. They were not edited.

**Mandatory gate.** N7 must be resolved before real market collection starts and before any
dataset is used for model training. The resolution must cover, and none of it is implemented
now:

1. versioned integrity over the full receipt envelope;
2. protection of `receivedAt` and `availableAt`;
3. migration compatibility with existing V1 datasets, without rewriting history silently or
   presenting unprotected V1 times as authenticated;
4. trustworthy integrity references, held where whoever can edit the dataset cannot
   rewrite them.

### B5: reproduction

Real writer and store, disposable files, one injected fault. Minute 0 commits at availability
60. Minute 1, declaring 500, commits and its acknowledgement is lost.

Seven reproductions ran on the unfixed code: six failed, because a later write was accepted
(new session, direct call, another collector, unreadable outcome, apparently valid time) or
because the unconfirmed delivery was counted as refused. The seventh, a revision-only commit
never reported as rolled back, already passed (L3). All pass now. A confirmed write with the
same deliveries still refuses the earlier time as before.

### Outcomes of a write

| Outcome | Meaning | Watermark, sequences, counts | Writer and collector |
| --- | --- | --- | --- |
| `CONFIRMED_COMMIT` | Stored as asked | Advance | Continue |
| `CONFIRMED_ROLLBACK_OR_REJECTION` | Confirmed not stored by this delivery, including an unchanged retry | Unchanged; the refusal is counted | Continue, unless the refusal ends the session |
| `CONFIRMED_STATE_CHANGE` | Storage changed, but not as asked | Watermark advances; counted as reconciliation | **Blocked** |
| `UNKNOWN_PERSISTENCE_OUTCOME` | Nothing proves either way | **Nothing advances; no count claims committed or refused** | **Blocked** |

An outcome is unknown when any of these happens: the write raises an exception; a storage
failure is raised after every statement ran, including a busy database at COMMIT; the high
water read that confirms a refusal fails or moved; the acknowledgement does not match the
request. A failed verification does not prove a failed transaction, so it is unknown too,
even when the refusal happened before any statement. A busy database before the transaction
ran is a confirmed refusal, as before.

Storage reports whether a failure can still mean "committed" (`commitUncertain`), carried
through the batch result to the writer. The unconfirmed delivery has its own disposition and
counter (`UNCONFIRMED`, `unconfirmedFrames`). No sequence or identity is reused, and nothing
is retried.

### The barrier: two owners

| Owner | Set when | Refuses | Cleared by |
| --- | --- | --- | --- |
| `StoreBackedEvidenceWriter` | Before it asks storage to change; released only by a confirmed commit, refusal or unchanged retry | Every later `write` (`RECONCILIATION_PENDING`), before reading or writing anything; `sessionAvailability` answers `RECONCILIATION_REQUIRED` | Nothing |
| `OfflineMarketCollector` (through its sessions) | Unknown outcome, state change, a writer that answers it is blocked, an escaping `Error`, or a writer found blocked when a stop completes | Every new session of that collector (`RECONCILIATION_REQUIRED`), whatever its identifier or claimed time | Nothing |

There is no reset method. The two do not depend on each other: the collector latches even over
a writer that does not block itself, and the writer refuses other collectors and direct calls.
A new session identifier, a late callback or `stop` clears neither.

**R3:** the collector claim held only for calls made one after another. With concurrent calls a
session could start after the barrier (audit finding N9). Fixed in 3.a.6-R3.

**Safe stop:** the affected session fails at once. Queued deliveries are recorded as
discarded and never sent; later offers are refused as not collecting; its report is UNKNOWN
with no persisted evidence and no coverage.

**Other collectors sharing the writer** learn of the block at their next write, which is
refused and ends their session, or when a stop completes, which then records
`RECONCILIATION_PENDING` and reads UNKNOWN. A session that ended earlier keeps its report.

### What the barrier does not cover

* It lives in memory. **A new writer, a restarted process or another process starts
  unblocked.** Constructing another writer is not a recovery: nothing has been reconciled.
* There is no reconciliation procedure. Until one exists, a blocked writer stays unusable.
* A session of another collector that is still running reads as it did until it writes or
  completes a stop. Its own deliveries are confirmed; it is not told.
* A busy database at COMMIT blocks the writer although SQLite normally keeps nothing then.
  This trades availability for safety and has not been observed on Android.
* Another `ValidatedEvidenceWriter` implementation must block itself as its contract says;
  the collector's own barrier does not depend on it.

Durable uncertainty and reconciliation are gates before live collection.

### B6: reproduction and cause

Direct SQL on disposable databases; the published write APIs cannot create these rows.
The host driver converts invalid UTF-8 to U+FFFD, so an identifier read back no longer named
its row: a sweep ended CLEAN, `sessions` repeated or skipped rows, and with more than one
page of sessions capture was complete with 1 of 3 receipts and `storedRange` was short.
Reproductions of these, of N4 and of N6 failed on the unfixed code and pass now. A quote
whose symbol bytes were replaced by invalid ones also swept CLEAN and captured as complete
before R2; the same change to a bar was already caught, because bar history is looked up by
the symbol's bytes.

### Strict decoding

* Text is selected as `'x' || hex(column)` and decoded in Kotlin with a UTF-8 decoder that
  reports, never replaces. A stored U+FFFD, other valid text and characters outside the basic
  plane read back unchanged; nothing is normalized. Domain validation runs after decoding.
* A text column of another storage class, an integer column holding a non-integer, or text
  over 65536 bytes is reported unreadable **without being loaded**.
* A database whose encoding is not UTF-8, or whose metadata does not read exactly, is
  incompatible. A stored dataset identifier with invalid bytes matches no requested one.
* Covered: every text column of the six evidence tables and the metadata read by the
  history reader (session, dataset, source and feed, symbols, event, logical and revision
  identifiers, lineage). A test changes each text column in turn.
* **Not covered:** `verifyIntegrity` and the writer's own store reads still use the driver's
  conversion, as published.

### Pagination

Only a row that reads back exactly can position a page. A listing, capture or range read that
meets any other row ends in `IntegrityFailure`; it never converts it, repeats it or passes
over it. **R3:** this held only for rows a query selected. `barHistory` selected by identity
columns in SQL and passed a damaged row over (audit finding B7). Sweep traversals resume from the stored row, as in R1. Tested with 255, 256, 257 and
700 sessions, with malformed identifiers before the first valid one, inside a page, closing a
page, opening the next, after the last, several at once and as blobs; and with valid
non-ASCII identifiers.

### Snapshot completeness

A capture is refused unless, inside one read transaction:

* every session row reads exactly, and each session's prefix equals its high water with
  nothing beyond it and no mistyped sequence or time column;
* no receipt belongs to no session of its source;
* every committed receipt of every session rehydrates and has its session's source.

Only then are the receipts filtered by source, instrument, range and cutoff. The three-session
case now captures all three, or nothing. `storedRange` checks prefixes and unowned receipts.
`load` still reads only the pinned prefixes inside the bounds and proves both digests, so an
omission or change there is refused. `receipts` and `barHistory` check the pinned prefixes
for missing rows and mistyped columns and validate the rows they return; they do not read
every receipt, so only capture and sweep make a whole-dataset statement.

**R3:** the sentence on bounded reads was wrong. Only sequence and time columns were checked,
so a damaged identity or event type left a receipt out of a `Complete` answer (B7), and an
orphan high-water row left capture `Complete` (N8). Both are superseded by 3.a.6-R3.

### Sweep guarantees

CLEAN now means, in addition to R1: every session identifier, receipt, revision, lineage and
flag judged was read as its exact stored bytes. An unreadable row is a finding and leaves the
sweep INCOMPLETE; valid rows beside it are still judged; nothing is repaired. CLEAN still
does **not** prove that a receipt's receipt or availability time is authentic or unaltered
(N7, scope above).

### N3 to N7

| ID | Disposition |
| --- | --- |
| N3 | **Fixed.** A provider error whose signal does not fit is recorded as lost from its earlier declared time, so every cutoff from then on is declared truncated, with no exact counts. Tested one below, at and above the limit, after saturation, with a lost interruption, before and after the truncation and at captured boundaries. The log stays bounded. An error offered after the log is full is refused unread: it is not counted as a provider error, and the report says it is truncated |
| N4 | **Fixed.** A receipt whose sequence is not an integer is unreadable and refuses the read, so the traversal ends |
| N5 | **Fixed (test).** Guard: `SemanticIntegritySweep.revisionChains`, the report made for a group or row that cannot be read. Invariant: no stored revision group is passed over without a finding and an unverified count. A directed test builds a group only that phase can see; removing only the report makes it fail with a CLEAN result |
| N6 | **Fixed** for capture (see above) and for mistyped columns in bounded reads and the stored range. **R3:** not for mistyped identity columns in bounded reads (B7); superseded |
| N7 | **Not fixed. ACCEPTED_V1_LIMITATION_PENDING_RUNTIME_READINESS** (decision, scope and gate above). Reproduction (pinned by a test): change `available_sec` of a stored quote; the sweep stays CLEAN and `verifyIntegrity` valid; a new capture selects by the altered value and is complete without the quote below it; a snapshot captured earlier refuses to reload. Severity INFO in the audit; it needs the append-only triggers removed or the file edited, and is a property of the published schema V1. Reason for deferral: no V1 fingerprint covers a receipt's receipt or availability time; fixing it needs a new schema or fingerprint version, which is not authorized |

### Quality policy and UX-02

**Policy V4**, a new version: V3 would read the same observations differently, so results are
not reinterpreted under the old label. V4 counts unconfirmed deliveries apart from refused
ones, adds `RECONCILIATION_PENDING`, and reads UNKNOWN for a refusal made while
reconciliation is pending or a session ending while its writer is blocked. A report keeps the
policy version it was made with; no report or observation is persisted.

UX-02 shows these states as **"No se pudo confirmar el guardado"**, "La recolección requiere
revisión." and "Próximo paso seguro: no uses estos datos hasta revisar qué quedó guardado.",
with rejected deliveries and missing periods "No disponible". The application still passes no
report. UX-03 stays disconnected from real storage until a safe reader is implemented and
validated; no history is fabricated. Published UX/UI stays **10/100**; the unpublished
candidate is **15/100**. No new UX increment. "Vinculación con Alpaca" (secure credentials,
status, explicit verification, Paper or Real) remains a future Settings requirement.

### Production files changed by R2

`storage/MarketSql`, `MarketDatasetStore`, `MarketDatasetReader`;
`ingestion/OfflineDatasetBatchIngestor` (published file, new to the phase),
`ValidatedEvidenceWriter`, `StoreBackedEvidenceWriter`; `collector/CollectorModels`,
`OfflineCollectorSession`, `OfflineMarketCollector`; `quality/DatasetQualityEvaluator`,
`DatasetQualityReport`, `SessionObservations`; `history/MarketHistoryRepository`,
`SemanticIntegritySweep`; `ui/dashboard/VelaDataQualityPresentation`,
`VelaStatusOverviewContent`. No new production file. The phase is now 57 paths.

### Changed existing tests

No test or scenario was removed or skipped.

| Test | Old expectation | Why it was unsafe or incomplete | New expectation | Replacement coverage |
| --- | --- | --- | --- | --- |
| QualityClockRemediationTest, "an unconfirmed write moves neither watermark and its report stays unknown" | A new session commits availability 120 afterwards | It required the B5 behaviour | Every restart is refused at 120, 510 and 10000; one session, two writes | UnconfirmedPersistenceTest, both randomized tests |
| CollectorIngestionIntegrationTest, "closed store ends with unknown quality instead of a false count" | The same collector answers `STORAGE_UNAVAILABLE` | The barrier must answer first | Same collector `RECONCILIATION_REQUIRED`; a new one still `STORAGE_UNAVAILABLE` | Both assertions kept in the test |
| OfflineCollectorSessionTest, "each writer refusal is typed…" | `PERSISTENCE_UNCONFIRMED` is REJECTED | Unknown is not a rejection | UNCONFIRMED for that case; others unchanged | Failure matrix |
| StoreBackedEvidenceWriterTest, "L3 a retry that materializes a missing revision…" | The same writer classifies the next retry as unchanged | A state change must block | The same writer refuses; a new one classifies it unchanged | Kept in the test |
| StoreBackedEvidenceWriterTest, "storage failure is confirmed unchanged while an unreadable outcome stays unconfirmed" | Rejection `PERSISTENCE_UNCONFIRMED` | Typed as a rejection; writer kept accepting | `Unconfirmed`, then `RECONCILIATION_PENDING` | Failure matrix |
| DatasetQualityEvaluatorTest, no evidence; every reason | Policy 3 | Policy changed | Policy 4; `RECONCILIATION_PENDING` reads UNKNOWN | — |
| VelaDataQualityTest, "unconfirmed storage shows unavailable instead of a rejected count" | "Calidad todavía no evaluada" | Unknown storage looked like no evaluation | The review wording | Three new cases |
| CollectorFixtures, balance check | No unconfirmed term | New counter | Includes `unconfirmedFrames` | Every balance assertion |
| MarketSnapshotTest, "a writer cannot commit while a capture holds its read transaction" | Hooked the literal `SELECT *` receipt query | The select list changed | Hooks the paged receipt read | Same assertions |

New tests: 62 cases per variant (2872 to 2934; suites 159 to 163). New classes:
`UnconfirmedPersistenceTest` (22), `UnconfirmedPersistenceRandomizedTest` (2),
`StrictIdentityTest` (26), `ProviderErrorTruncationTest` (6). Added to existing classes:
`VelaDataQualityTest` 3, `SweepRemediationTest` 1, and one generated case each in
`OfflineCollectorSessionTest` and `DatasetQualityEvaluatorTest` for the new reason. That new
reason renumbers some generated cases; matched by name, every published case (2689) and every
earlier candidate case (2872) is still present.

### Randomized results

Seeded, disposable files, identical totals in Debug and Release.

* **Real writer and store** (120 runs; shared writer, several collectors, direct calls):
  111 runs reached an unknown outcome (25 lost acknowledgement, 68 unreadable storage, 18
  refusal that could not be verified). 2055 deliveries, 647 commits, 1297 confirmed
  refusals, 3674 earlier declared times, 304 terminations. After the uncertainty: 849 restart
  attempts, 535 direct calls, 1400 refused continuations, **0 violations** (no stored byte of
  any table changed).
* **Collector barrier alone**, over a writer that never blocks (120 runs): 84 raised it
  (blocked 17, state change 19, exception 26, mismatch 6, unconfirmed 16); 230 commits, 677
  restarts and 3674 deliveries refused; no write was asked after a barrier.

### Mutations

One at a time in a disposable checkout, exact bytes restored and compared. Detected means
that tests ran and some failed.

**55 mutations** (25 on R2 changes; 30 carried over for B1 to B4, cursors, snapshots, sweep,
replay, quality and ingestion guards). First pass: all 55 launched; **54 ran their selected
tests to the end and 1 was interrupted**. Result: **53 detected** (52 completed runs and the
interrupted one), **2 survived**.

**Interrupted run, not a completed validation:** *session listing passes over an unreadable
row*. It reported 15 tests, of which 3 pagination assertions failed and 1 was reported
skipped, and then the Gradle test process could not complete; the same history filter
otherwise runs 126 tests. The cause was not established. It counts as detected only because of
those 3 assertion failures. **R3:** the cause is established and was recorded in that run's
own executor report: an unbounded test loop exhausted the heap (see 3.a.6-R3, N10). The tests that did not execute give no evidence about this
mutation, and it was not run again, so no completed execution of it exists.

The two survivors:

* Encoding check removed: the UTF-16 test passed without it, because an ordinary UTF-16
  database also fails the metadata comparison. Added a test whose stored metadata bytes spell
  the expected text, which only the encoding check refuses.
* Writer reports an escaping exception as a busy database: no public input makes ingestion
  throw, since storage turns every exception into a typed failure. The branch is defensive;
  the added test forces it by removing the ingestor's configuration through reflection.

Both were run again with those tests, completed and detected: **55 of 55 detected**, 54 of
them by a completed run and 1 only by the interrupted one. Each mutation's bytes were
restored and compared after it, and at the end of each pass the checkout matched the
validated sources.

| Required directed mutation | Failing tests | Observed failure |
| --- | --- | --- |
| Collector barrier removed | 3 of 69 | A session started after the barrier (also in the randomized test) |
| Writer barrier removed | 10 of 69 | A blocked writer committed (also in the randomized test) |
| Strict decoding replaces invalid bytes | 11 of 126 | Invalid identifiers read as valid; one of the 11 is a source scan matching the word `REPLACE` |
| Session listing passes over an unreadable row | 3 | Listing ended without the failure. **Interrupted run** (see above) |
| Capture passes over an unreadable session | 7 of 126 | Complete result where a failure was required |
| Capture reads by SQL range instead of the whole prefix | 2 of 126 | Complete snapshot with a receipt left out |
| Lost provider error dated late (N3) | 3 of 225 | Truncation hidden at the earlier time |
| Revision group report removed (N5) | 1 of 126 | Sweep CLEAN where INCOMPLETE was required |

### Validation (offline host)

Fresh `--rerun-tasks` runs on a disposable checkout of the baseline plus the 57 phase paths.

| Run | Suites | Tests | Failures, errors, skipped |
| --- | --- | --- | --- |
| `testDebugUnitTest` | 163 | 2934 | 0, 0, 0 |
| `testReleaseUnitTest` | 163 | 2934 | 0, 0, 0 |
| Targeted Debug (history, collector, quality, ingestion, storage, domain, UX-01 to UX-03) | 47 | 757 | 0, 0, 0 |
| Targeted Release | 47 | 757 | 0, 0, 0 |

* **Audit probes** against R2: 448 snapshots and 17920 replay positions reproduced. The R1
  audit's randomized reproduction, adapted to refused starts: 104 unknown outcomes, 4482
  attempts to get around the refusal, 0 changes after an unknown outcome, 0 order violations,
  0 false rollbacks (the R1 candidate committed an earlier availability 53 times in 36 of 120
  runs). Of 67 probe cases 16 failed unadapted: 6 assert behaviour removed on purpose, 1
  passes once it continues on a new collector, and 9 require a session to start after an
  unknown or unrequested outcome, which R2 refuses.
* **Safety scan:** `allowed_phase2v_submit=11 suspicious=0 forbidden=0`.
* **Lint is not green.** `lintDebug` and `lintRelease` fail as the published baseline does:
  1 error (`NewApi`, `Symbols.kt:40`), 14 warnings, 1 information. 0 new and 0 removed
  findings; no suppression added.
* `git diff --check` passes. Physical schema V1, its fingerprint, 7 tables, 7 explicit indexes,
  16 triggers and operational Room v9 are unchanged; no migration.
* No device, emulator, instrumentation, installation, broker request, WebSocket, Paper
  submission or model training. No installed database was accessed.

Evidence of these runs: `C:\Android\audits\phase-3a6-r2-remediation-20261128`; its recorded
result is the first verdict.

After the N7 decision only this report changed. Every other phase path still had the hash of
the state those runs validated. `StrictIdentityTest`, which holds the N7 regression, ran again
in Debug: 26 tests, 0 failures. The N7 measurement ran 25 alterations; none was accepted by a
previously captured snapshot.

### Remaining limitations

* **N7**, accepted for offline development only; mandatory gate above.
* **The persistence safety latch lives in memory** and **there is no durable reconciliation**:
  a new writer, a restarted process or another process starts unblocked, and a blocked writer
  has no recovery procedure. Gate before live collection.
* One required mutation, the session listing one, has only an interrupted execution.
* All other limitations of the barrier and of strict decoding listed above.
* No trusted clock or admission policy (R1). Ordering across writers, processes and restarts
  is unresolved. Observations, boundaries, cursors and sweep states live in memory.
* The new SQL of this phase, including `hex`, `typeof` projections, `pragma_encoding`,
  `pragma_table_info` and the unowned receipt query, **has never run on Android**. There is no
  Android read adapter. The behaviour of a COMMIT failing busy on Android is unknown.
* Capture reads the whole dataset; memory and time on a device are unmeasured.
* Requirements before real collection listed earlier remain.

NEXT: an independent final audit of 3.a.6 including R1 and R2, in a genuinely new
conversation. Publication only after its approval. 3.a.7, UX-04 and live collection are not
started.

## Independent audit of 3.a.6 + R1 + R2 (2026-11-28 to 2026-11-29)

Performed in a new assistant conversation, separate from the work it audited. It is an AI
review, not a human certification. Decision: **BLOCKED_3A6_R2_PUBLICATION**. This verdict
stands as history, as do the earlier blocked decisions above. Nothing was staged, committed
or pushed. Report and probes: `C:\Android\audits\phase-3a6-r2-final-audit-20261128`.

| ID | Severity | Finding |
| --- | --- | --- |
| B7 | MEDIUM | `barHistory` answered `Complete` while leaving out a stored receipt whose identity was damaged: a corrected bar read with its old value, a single damaged bar read as an empty page. `receipts` left out a receipt whose event time was moved |
| N8 | LOW | Capture was `Complete` after a session was deleted from outside while its high-water row remained |
| N9 | LOW | With concurrent calls over a writer that does not block itself, a session could start after the collector barrier (14818 of 60000 runs; 0 of 1500 over the real writer) |
| N10 | LOW | One regression test looped without a bound and exhausted the heap under a traversal defect |
| N11 | INFO | A session deleted together with its high-water row is detected by nothing in V1 |
| N12 | INFO | An `Error` escaping `writer.inspect` drops that delivery from counters and quality (published 3.a.5 behaviour) |
| N13 | INFO | `verifyIntegrity` reports valid for identity columns stored as blobs (driver conversion, published behaviour) |
| N14 | INFO | The V1 scope of `CLEAN` was stated only in this report; one table called a new writer "Recovery" |

## 3.a.6-R3 — Historical Completeness and Concurrent Collector Safety

Date: 2026-11-29. Baseline `718bd7957425d4d805614face8fd6ca71eeada39`. Owner authorized a
scoped remediation. No stage, commit or push. **Not independently audited**: it was
implemented in the same assistant conversation that performed the audit above, so that
conversation cannot audit it.

**Verdict: PASS_3A6_R3_REMEDIATION_IMPLEMENTED** (host validation). B7, N8, N9 and N10 are
resolved within the contracts and limits below. **N7 and N11 are not fixed.** This is not an
audit approval: the candidate stays unpublished.

### B7: original reproductions

Disposable databases, direct SQL with the table triggers removed and restored. Written first
and run against the unfixed code: 15 of 18 new tests failed there, for the reasons below and
for N8 and N9; the 3 that passed are controls.

| Case | Unfixed | Now |
| --- | --- | --- |
| Price 2 corrected to 3, correction row's symbol bytes damaged | `barHistory` `Complete` with 2 | Integrity failure |
| The only bar's symbol bytes damaged | Empty `Complete` page | Integrity failure |
| A correction's event time moved out of range | `receipts` and `barHistory` `Complete` without it | Integrity failure |

**Root cause.** Both reads selected rows in SQL by stored values (identity columns, event
type, event time) and decoded only what came back. Strict decoding of the returned rows could
not show that every required row had been returned.

### Historical completeness: one verified-read boundary

`history/VerifiedScope` is new. Every public read that selects stored evidence by its values
passes it inside its own read transaction, before any selection, so verification and selection
see the same state. `load` reads the pinned prefixes of its snapshot and is proven by the two
digests instead; the sweep keeps its own phases. Nothing is cached between reads or pages, and
nothing is repaired.

* **Whole dataset.** Row total within the limit; no receipt without its session and source;
  every session, its high water and prefix; every receipt rehydrates with its session's
  source; every revision rehydrates from the receipts it cites with matching lineage and
  flags; SQLite's foreign key check (high water, lineage, flags and parents) and integrity
  check (including indexes against their tables). Each traversal must judge exactly the stored
  number of rows, so one that repeats or passes over a row fails.
* **Pinned scope.** Every receipt of every pinned prefix, read by position (`0..high-water`,
  each exactly once), rehydrated; every stored revision that cites one of them or belongs to
  one of their minutes rehydrates with matching lineage. In-bounds receipts of unsupported
  versions refuse the read.
* `barHistory` also judges **every** minute of the scope on every page: the replayed revisions
  are stored unchanged at their positions; the next stored one is available after the cutoff
  or cites a receipt outside the pinned scope; the selection by minute returns exactly as many
  receipts as the verified prefixes hold; and no stored revision inside the bounds is left
  that neither a judged minute nor later evidence accounts for. A replay failure is reported
  as before.

`MarketDatasetReader.read` and `MarketReadView` are now internal: the view returns rows
selected by their values and states nothing about completeness.

### Public reads and their contracts

| Read | Declared scope | Verified before selection | Selection | Pages | `Complete` means | Fails with |
| --- | --- | --- | --- | --- | --- | --- |
| `identity` | Dataset identity | Schema and metadata (reader) | One row | None | The identity of an openable dataset | Unavailable |
| `sessions` | Sessions stored now | Whole dataset | Session order | Bound to reader and dataset state | Every session listed | Integrity failure, invalid request after any change, capacity, unavailable |
| `instruments` | Series stored now | Whole dataset | Series order | As `sessions` | Every series listed | As `sessions` |
| `storedRange` | Bars of one source stored now | Whole dataset | Per session prefix | None | First and last bar of committed prefixes | Integrity failure, capacity, unavailable |
| `capture` | A request over the current dataset | Whole dataset, then selected minutes against stored revisions | Session prefixes | None | A verified snapshot of the request | Integrity failure, capacity, unavailable. Never a partial snapshot |
| `load` | A snapshot's pinned selection | Session prefixes, then both digests | Pinned prefixes inside the bounds | None | The same content as captured. Nothing about other rows | Invalid snapshot, integrity failure, capacity |
| `receipts` | Pinned prefixes inside the bounds | Pinned scope, every page | Verified rows | Bound to reader and specification | No receipt of the scope left out of the pages | Invalid bounds, integrity failure, capacity |
| `barHistory` | The same, as canonical minutes | Pinned scope and every minute, every page | Verified minutes | As `receipts` | The history that pinned evidence and storage establish | The same |
| `MarketHistorySummaries.query` | One period and source | `storedRange` and `capture` | Their results | None | Observed, or no data | Inconsistent, too large, failed. A dataset too large to verify is "failed", not "too large" |
| `summarize`, snapshot reads, replay clock | A verified snapshot in memory | Done by capture or reload | In memory | Bound to snapshot content, position and query | As their snapshot | Out of scope, invalid request |
| `SemanticIntegritySweep` | Whole dataset, in steps | Its own phases | Traversal | State of the issuing sweep | `CLEAN`: judged within V1 | Findings, incomplete, boundary changed |

**Pinned versus current.** Evidence written later does not change `receipts`, `barHistory` or
`load` bounded by earlier prefixes (tested, including later corrections declaring an earlier
availability). Damage in rows outside the pinned scope refuses every current read and leaves
those pinned reads as they were. That includes a high water raised past the receipts of a
pinned session: something is missing after the pinned prefix, so current reads and capture
refuse it and pinned reads answer unchanged. Three deliberate exceptions fail closed: damaged later
evidence or revisions **of a pinned minute** refuse the pinned read; `barHistory` is refused
by an **unreadable** later revision of a pinned series inside its bounds, because nothing can
show it is unrelated; and so is a read when SQLite structural damage makes a selection
disagree with the verified rows.

**Changed behaviour.** A hand built specification that leaves out a session whose evidence
sits inside a stored chain is now refused by `barHistory` instead of replaying a history that
never existed. Bounds that stop before later revisions still answer. A capture is now also
refused by structural damage anywhere, including an invalid revision outside the request;
semantic problems outside the request still do not refuse it.

### Limits and cost

`HistoryLimits.maxVerifiedRows` (default and maximum 200000): whole-dataset reads count the
rows of the six evidence tables, pinned reads the pinned receipts. Beyond it the answer is
`CapacityExceeded(VERIFIED_ROWS)`: unverified, never partial. Verification reads 256 rows at a
time and keeps minute keys and one receipt per minute, not the evidence. **Every call and every
page verifies its whole scope**, so paging costs pages times scope. Measured on this host: 45
receipts, 350 statements per `receipts` page and 629 per `barHistory` page; listing 700
sessions page by page went from 2.3 s to 17.5 s. Time and memory on a device are unmeasured;
optimization is runtime readiness work.

### What the boundary does not establish

| Property | Established | Not established |
| --- | --- | --- |
| Structural consistency | Exact bytes, types, rehydration, ownership, SQLite structure | Anything about rows that no longer exist |
| Semantic consistency | Replayed history agrees with stored revisions (capture, `barHistory`, sweep) | Provider correctness or finality |
| Query completeness | Nothing of the declared scope left out | Provider coverage or a market calendar |
| Snapshot reproducibility | The same content from the pinned prefixes | Persistence of the manifest |
| Original data authenticity | Nothing | Times of uncited receipts (N7), deleted sessions (N11), coordinated external rewrites |

Neither `CLEAN` nor `Complete` authorizes training or trading.

### N8: session ownership

The whole-dataset boundary runs the foreign key check, so an orphan high-water row, a high
water owned by an unknown or unreadable identifier, lineage or flags without their rows and a
receipt without its session refuse `capture`, `sessions`, `instruments` and `storedRange`. A
missing high-water row, a high water beyond its receipts and a receipt filed under another
session are refused by the session and prefix checks. A registered session without receipts
stays valid and is listed as empty. Nothing is repaired, deleted or invented.

**N11 stays open.** A session deleted together with its high-water row leaves capture
`Complete`, the sweep `CLEAN` and `verifyIntegrity` valid; only an earlier snapshot notices. A
test pins this, so that closing it is a visible change. A digest over surviving rows cannot
prove that deleted rows never existed. **Added to the mandatory gate before real collection or
training:** trusted integrity references must protect receipt content and times **and**
dataset membership, session existence and detectable omission of evidence.

### N9: concurrency contract

`OfflineMarketCollector.start` holds the collector and its latest session for its whole
decision, so no call on that session, from any thread, comes between the barrier check and the
next session. A session that ended while a delivery is in flight still counts as active. Calls
made back from inside a write, or from the writer during a start, admit no session, process no
other delivery and complete no stop. Lock order: collector, session, writer. A write in flight
finishes and its outcome is recorded before another thread's call on that session proceeds;
**nothing cancels it**, and no cancellation is presented as a rollback. A writer must not wait
inside a call for another thread that calls the same collector. The writer barrier and the
three persistence outcomes are unchanged. All of this holds inside one process and in memory:
a new writer, another process or a restart is still unprotected.

### N10: bounded traversals

Every pagination and traversal loop in the phase's history tests now has an explicit bound,
and paged reads assert that the continuation advances, with a message. A shared helper
(`followPages`) fails on a repeated cursor. The host read fixture now keeps each distinct
statement text once: a verified read runs many statements, and keeping every execution
exhausted the 384 MB test heap in an earlier audit probe.

### N12 to N14

| ID | Disposition |
| --- | --- |
| N12 | Unchanged, runtime readiness: published 3.a.5 behaviour; the real parser is bounded, so it needs a JVM error |
| N13 | Unchanged, runtime readiness: `verifyIntegrity` is not on a history, snapshot or sweep path; the new boundary reads exact bytes |
| N14 | Addressed: the V1 scope is now stated in the sweep, repository and boundary documentation, and the "Recovery" table carries a correction |

N7 is **unchanged**: ACCEPTED_V1_LIMITATION_PENDING_RUNTIME_READINESS, not fixed. Its
acceptance is not extended: a changed time of a receipt that a revision cites is now refused
by `receipts` and `barHistory` as well as by capture and the sweep. An uncited receipt whose
availability is moved can still fall outside a cutoff in every read, which is N7.

Quality policy stays **V4**: no observation is read differently. UX-01 to UX-03 are unchanged
and UX-03 stays disconnected. Published UX/UI stays **10/100**; the unpublished candidate is
**15/100**. "Vinculación con Alpaca" (secure credentials, status, explicit verification, Paper
or Real) remains a future Settings requirement.

### Changed files

Production, relative to the candidate audited above:

| File | Change |
| --- | --- |
| `history/VerifiedScope.kt` (new) | The verified-read boundary |
| `history/MarketHistoryRepository.kt` | Reads that select by stored values pass it; `barHistory` judges every pinned minute on every page |
| `history/MinuteGroupVerifier.kt` | Judgement of a stored chain against pinned evidence |
| `history/HistoryModels.kt` | `maxVerifiedRows` and `VERIFIED_ROWS` |
| `history/MarketHistorySummary.kt` | A dataset too large to verify is reported as failed |
| `history/SemanticIntegritySweep.kt` | Documentation only |
| `storage/MarketDatasetReader.kt` | Internal read and view; three reads for the boundary |
| `collector/OfflineMarketCollector.kt` | Serialized start |
| `collector/OfflineCollectorSession.kt` | Accounting of a delivery in flight |

Tests: `HistoryCompletenessTest` (new, 24 cases) and `CollectorConcurrencyTest` (new, 9);
changed `MarketHistoryFixtures`, `MarketHistoryIsolationTest`, `StrictIdentityTest`,
`CursorIsolationTest`, `MarketHistoryRepositoryTest`, `SweepRemediationTest` and
`MarketReplayTest`. Documentation: this file. No schema, Room, build or dependency file changed.
The whole unpublished phase against the published baseline is 60 paths: 27 modified and 33 new
(26 production, 32 test, 2 documentation).

### New regressions

33 cases. `HistoryCompletenessTest`: the three B7 reproductions; damage to receipts, revisions,
sessions, high water, lineage and flags across the reads, between pages and in referenced times (5);
N8 reproduction, relationships, control and the pinned N11 limitation (4); later evidence, damage
outside the scope and inside a pinned minute, partial pins (4); orphan, surplus, unestablished and
unreadable revisions (4); a damaged session without receipts, capacity and two disagreeing indexes
(4). `CollectorConcurrencyTest`: four reproductions that failed on the unfixed code, calls blocked
behind a write, simultaneous starts, a start from inside the writer, and randomized runs over a
writer that does not block (150 seeds) and over the real writer (100 seeds).

### Changed expectations in existing tests

All are tests of this unpublished candidate; R3 changed no test file of the published commit. No
assertion was removed or relaxed.

| Test | Change | Reason |
| --- | --- | --- |
| `MarketHistoryIsolationTest` | The expected history file set includes `VerifiedScope.kt` | New production file |
| `StrictIdentityTest`, a listing that never skips | A listing that stops before its last page must stop with an integrity failure; any ending passed before | Stricter |
| `StrictIdentityTest`, other listing and scan loops | Bounded, with progress assertions | N10 |
| `CursorIsolationTest`, `MarketHistoryRepositoryTest`, `SweepRemediationTest` (3 loops), `MarketReplayTest` | Bounded, with progress assertions; same expected results | N10 |
| `MarketHistoryFixtures` | Keeps each distinct statement once; shared bounded paging and damage helpers | N10 |

### Earlier probes against the remediated code

No production file changed after these runs.

* Probes of the earlier audits, as adapted by the audit above: 68 tests, 15 failures. All 15 also
  failed in that audit, and each expects behaviour that earlier remediations changed on purpose:
  quality clock (P1 to P3), policy version (Q9), sweep state ownership and session identifiers
  (P6, P7) and the barrier after an unconfirmed write (U1, U1b, U3 to U5, U8 to U10, R1).
* Probes of the audit above: 31 of 31 passed.
* Snapshot persistence: 60 seeds, 1558 commits, 231 behind the watermark, 476 corrections, **448
  snapshots**, 89 refused, **17920 replay positions**, 3382 pages (3398 before: the `barHistory`
  scan now counts only pinned minutes). A second probe: 292 snapshots, 15140 positions.
* Sweep corruption: 1096 changes, false `CLEAN` 0.
* Column corruption: 998 changes. `Complete` but different: `barHistory` 0 (54 before), `receipts`
  12 (24 before). The same 12 changes also pass capture and the sweep: times of receipts that no
  revision cites (N7).
* Barrier: 104 unconfirmed outcomes, 4482 bypass attempts, no storage change after an unknown
  outcome. 240 seeds with 9600 deliveries, no violation.
* Race: sessions admitted after the barrier 0 of 60000 over the non-blocking writer (14818 before),
  0 of 1500 over the real writer.
* N7 reproduction: 25 alterations, 10 detected, 15 undetected (unreferenced receipts); a pinned
  reload accepted none.
* Deletion: with the high water left, capture now refuses, as the sweep and a pinned reload already
  did; with it deleted too, nothing in V1 notices except an earlier snapshot (N11).

### Randomized results of the validated sources

Debug values; Release is equal except where shown. Counts of the threaded runs vary with
scheduling.

| Run | Result |
| --- | --- |
| Concurrent starts, 6000 iterations | 0 sessions admitted after the barrier |
| Non-blocking writer, 150 seeds | 6497 writes, 7532 sessions, 232 latched collectors, 7303 starts refused after a barrier, 0 violations (Release 6618, 7598, 240, 7432, 0) |
| Real writer, 100 seeds | 100 unknown outcomes, 785 commits, 251 refused as pending (Release 254); no storage change after an unknown outcome |
| Persistence, 120 runs | 111 uncertain (25 lost acknowledgement, 68 unreadable, 18 unverified refusal), 849 restart attempts, 535 direct calls, 1400 refused continuations, 0 violations |
| Collector latch, 120 runs | 84 raised, 677 starts and 3674 deliveries refused |
| History, cutoff | 1040 commits, 229 snapshots, 195 writes behind, 1757 positions; 303 commits under cutoff checks |
| Quality clock, collector | 1850 refusals, 17460 historical reports, 4700 unavailable; 419 commits |

### Mutation evidence

Disposable checkout, one mutation at a time, original bytes restored and compared. A mutation counts
as detected only through assertion failures of a completed run; a compile error, crash, memory
exhaustion or timeout does not count. Numbers in brackets are failing assertions.

The first round ran 47 mutations: 42 were detected, 5 were not.

| Not detected in the first round | Cause | Second round |
| --- | --- | --- |
| Surplus stored revision never judged | No test stored one | Test added: detected (1); the mutant answered `Complete` |
| Pinned count of a minute unchecked | Another check answered first | Test added: detected (1); the mutant read price 2 without a pinned correction |
| Boundary passes over a damaged session | Only sessions with receipts were damaged | Test added: detected (1); the mutant answered a first page |
| Start from inside the writer admitted | The test double recursed to `StackOverflowError`, not an assertion | Double bounded: detected (1) |
| Session listing guard alone removed | The guard cannot be reached behind the dataset boundary | Expected; not rerun |

**Result: 46 of 47 detected by assertion, one expected survivor.** Between the rounds only tests
changed: three cases added, one test helper given a parameter that keeps its default and one test
double bounded. The 42 first round detections were not run again after those additions.

| Removed | Mutations |
| --- | --- |
| B7 verified-read requirement | whole boundary (10), capture (7), listings (10), dataset receipts (2), dataset revisions (2), pinned revisions (3), cited revisions (1) |
| B7 completeness checks | pinned receipts (2), stored chain (2), surplus revision (1), orphan revisions (2), minute count (1), capacity (1) |
| N8 and structure | ownership (2), structure (1) |
| N9 | start serialization (1), session with a write in flight (1), start from the writer (1), nested delivery (1), stop in flight (1) |
| B5 | collector barrier (7), writer barrier (12), writer released after unknown (2), commit certainty (1), unknown treated as rejection (21) |
| B1 to B4, B6, N3, N5 | strict UTF-8 (13), damaged session (1), observation boundary (8), watermark (39), sweep ownership (3), session identifier (10), malformed group (6), lost error dating (3), revision guard report (1), truncated log (12) |
| Cursors, snapshots, replay | reader binding (2), listing boundary (1), high water (9), new session in an old snapshot (6), point in time (7), query availability (2), capture availability (5), replay boundary (3) |
| N10 listing mutation | guard alone (expected survivor), guard and boundary (6), the same without the progress assertion (6), the same on the history suite (14) |

**N10, the interrupted listing mutation**, now completes. With the listing guard and the dataset
boundary both removed, which restores the defect it exercised, 6 of 46 directed tests and 14 of 151
history tests fail by assertion, exit status 1, with no memory exhaustion or timeout. Without the
progress assertion the page bound alone still fails the same 6.

### Full validation (offline host)

Clean checkout of the published commit plus the phase files; sources hashed before the runs; forced
reruns, one at a time. Failures, errors and skipped tests are all zero.

| Run | Suites | Tests |
| --- | --- | --- |
| Full `:app:testDebugUnitTest` | 165 | 2967 |
| Full `:app:testReleaseUnitTest` | 165 | 2967 |
| Targeted Debug | 49 | 790 |
| Targeted Release | 49 | 790 |

Targeted cases by area, equal in both variants: history 154, collector 156, ingestion 197,
domain 102, storage 74, quality 56, UX-01 4, UX-02 23, UX-03 24.

No case of the published commit (2689 per variant) and none of the candidate audited above (2934)
is missing. Published cases are compared by name: parameterized cases changed their numbers
because the candidate adds enum values.

Earlier runs of this phase: the first full validation had one failure per run, in a new test that
expected a pinned read to refuse a high water raised beyond its prefix (the read correctly answers;
the test now says so). The second passed with 2964 and 787 tests and is superseded by this one
after the three added cases.

### Safety, lint and invariants

* Safety scan on the candidate, the published commit and the working tree: **allowed_phase2v_submit=11
  suspicious=0 forbidden=0**.
* `lintDebug` and `lintRelease`, candidate against the published commit: equal in both
  variants, 1 error (`NewApi`, `Symbols.kt:40`, published code), 14 warnings and 1 information;
  0 added, 0 removed. **Global lint is NOT green** and these tasks end in failure because of that
  error.
* `git diff --check` clean; no suppression or disabled test added.
* V1 schema, parser and canonicalization versions unchanged; Room stays at version 9; no migration.
* No device, emulator, installed database, broker, network, live collection, Paper submission, REAL
  unlock or training.

### Remaining runtime requirements

None is done. All come before real collection or training:

* Trusted integrity references for receipt content and times, dataset membership, session existence
  and detectable omission of evidence (N7, N11).
* A reconciliation barrier that survives a new writer, another process and a restart.
* Measured time and memory of verified reads on a device, and a design beyond 200000 verified rows
  that does not weaken the boundary.
* JVM errors during inspection (N12) and identity column types in `verifyIntegrity` (N13).
* Android runtime validation of this phase, not run.

### Status

**Implemented, not audited.** Next: a new independent risk-based audit in a separate conversation,
then controlled publication only if its gates pass. Nothing staged, committed or pushed. 3.a.7,
UX-04 and live collection are not started. Evidence:
`C:\Android\audits\phase-3a6-r3-remediation-20261129`.

## Final independent audit of 3.a.6 + R1 + R2 + R3 (2026-11-29)

Performed in a new assistant conversation that took no part in 3.a.6, UX-03, R1, R2 or R3. It is
an independent AI review, not a human certification. Baseline
`718bd7957425d4d805614face8fd6ca71eeada39`; candidate 60 paths, hashed at entry and unchanged
through validation. Evidence: `C:\Android\audits\phase-3a6-r3-final-audit-20261129`.

**Decision: READY_3A6_R3_TO_PUBLISH.** No CRITICAL, HIGH or MEDIUM finding is open. This audit
changed no production or test file; it added this section and one note at the top. The earlier
**BLOCKED** decisions stand as history. The decision covers offline correctness on the host. It
does not approve Android execution, live collection, training or trading. **N7 and N11 remain
unresolved.**

### What was checked

| Area | Result |
| --- | --- |
| B7 | Reproduced on the sources before R3 (damaged correction: `Complete` with the old price; damaged only bar: empty `Complete`; moved event time: `receipts` `Complete` without it). The candidate refuses all of them |
| Public reads against outside changes | 3672 generated single changes, 3219 effective. A read that answered with different content, or a `CLEAN` sweep over the changed file, appeared only in 32 cases of N7 (none on a cited receipt) and 2 of N17. The public read contracts above matched the code |
| Pinned reads | Over a changed file `receipts` and `barHistory` answered as before only for changes outside the pinned scope, new rows, a raised high water and uncited times (N7). While legitimate writes continued, 6115 checks over 1065 earlier specifications: no refusal, no changed answer |
| Transactions | Damage and legitimate appends injected before sampled statements of seven reads, both journal modes: no mixed or stale answer; injected failures left no open transaction or lock |
| N8, N9 | Reproduced on the sources before R3 (capture `Complete`; 3860 of 20000 starts after the barrier). Candidate: refused; 0 of 20000 |
| B5 and concurrency | While a write with an unknown outcome is open, calls that depend on it wait and then see the barrier. No retry, sequence reuse or further write; a confirmed rollback continues. 160 threaded seeds over the real writer with four fault kinds: no violation. R3's randomized runs repeated without violation |
| Snapshot and replay | Earlier probes repeated: 448 snapshots, 17920 replay positions; later writes claiming earlier times left old snapshots unchanged |
| B1 to B6, N3 | The earlier final audit's probes and N7 reproduction 32 of 32; older probes 67 with the 15 failures R3 lists, each a behaviour changed on purpose |
| N10 | The listing mutation completes by assertion: 6 of 46 directed tests, 15 of 154 history tests (R3's 14 of 151 plus one test added after that run) |
| Inspection (reach of N12) | 80028 adversarial and random inputs on a 256 KB stack: nothing thrown |
| UX-01 to UX-03 | Host tests pass. UX-03 stays disconnected with its button disabled: accepted. Nothing was rendered on a device |

### Validation (offline host)

| Run, in each of Debug and Release | Suites | Tests | Failures, errors, skipped |
| --- | --- | --- | --- |
| Full, candidate | 165 | 2967 | 0 |
| Targeted, candidate | 49 | 790 | 0 |
| Full, published commit | 146 | 2689 | 0 |

Clean checkouts, forced reruns, one at a time. All 2689 published cases are in the candidate,
compared by name (15 per variant are renumbered by new enum values). Changed expectations are
stricter or equivalent and follow documented contracts. Audit-only probes are not counted.

Safety scan (candidate, published commit, working tree): **allowed_phase2v_submit=11
suspicious=0 forbidden=0**. `lintDebug` and `lintRelease` equal the published commit: 1 error
(`NewApi`, `Symbols.kt:40`), 14 warnings, 1 information; 0 added, 0 removed. **Global lint is NOT
green.** `git diff --check` clean. Market Dataset V1 is unchanged (same schema fingerprint, 7
tables, 7 explicit indexes, 16 triggers); Room stays at version 9; no migration or repair.

### Mutations

40 mutations, one at a time in a disposable checkout, original bytes restored. Detection counts
only assertion failures of a completed run. **38 detected, 2 survived.** They cover the
verified-read boundary, omitted receipts, stored revisions, empty sessions, orphan high water,
collector synchronization, the writer latch and outcomes, strict decoding, snapshot high water,
availability, point in time, digests and pagination progress.

| Survivor | Disposition |
| --- | --- |
| Session listing guard removed alone | Unreachable behind the dataset boundary, which judges every session row the same way in the same transaction. Kept |
| Traversal row count unchecked (`VerifiedScope.traverse`) | **A missing test, not dead code** (N18). All 154 history tests pass without it. With an audit probe whose read source loses a traversal row, the candidate refuses all 12 reads; without the check, reads over a damaged revision or session answer `Complete`. No case tried reached it through the host adapter. Kept |

### Findings

| ID | Severity | Finding | Disposition |
| --- | --- | --- | --- |
| N15 | LOW | A writer that calls back into the collector (`start`, `state`, `sessions`, `reconciliationBarrier`) from inside a write, while another thread calls `start`, deadlocks (4 of 4). The published collector takes the same two locks in the same order (by reading, not run). The shipped writer never calls back and no application code calls the collector. The R3 contract does not forbid it | Runtime readiness |
| N16 | INFO | Beyond the accepted wording of N7 and N11: removing the last receipts of a surviving session, or all of them, with the revisions citing them and a matching high water, where nothing left refers to them; or rewriting the content of an uncited receipt and recomputing its fingerprints. Current reads and capture answer `Complete` and the sweep is `CLEAN`; after a removed correction, capture returns the earlier price. An earlier snapshot refuses to reload; after a rewrite, `receipts` and `barHistory` bounded by it still answer, because they check no digest | Mandatory gate |
| N17 | INFO | The provider or feed of a session without receipts can be changed to another valid code: `sessions` and capture differ, the sweep is `CLEAN` | Mandatory gate |
| N18 | LOW | No test exercises the traversal row count | Add one before any Android read adapter |
| N2 | LOW, carried | Capture does not check provider identity conflicts among non-bar receipts: with one injected from outside, capture is `Complete` while the sweep reports it | Runtime readiness |
| N12 | INFO | Reproduced: a `StackOverflowError` raised by `inspect` reaches the caller, and the stopped session then reports `COMPLETE_WITHIN_OBSERVED_SCOPE` with 2 offered and 1 committed. **That report is falsely healthy.** Published 3.a.5 behaviour, unchanged; it needs a JVM error, which no tested input produced | Deferred; fix before live collection |
| N13 | INFO | `verifyIntegrity` reports valid over an identity column stored as a blob; history reads refuse it and the sweep is incomplete | Deferred; runtime readiness |

N16 and N17 were not counted as blocking: nothing stored contradicts such a file (a removed tail
leaves a state the dataset could have had), so no check without an earlier trusted reference can
detect it. That is this audit's judgement. The owner's N7 and N11 decisions do not name these
cases.

### Performance (offline host, one machine, indicative only)

Every call and every page verifies its whole scope, so cost grows with pages times scope.

| Read | Before R3 | Candidate |
| --- | --- | --- |
| Existing 700-session pagination test | 2.25 s | 17.67 s |
| Listing 700 sessions with a receipt each, pages of 20 | 20 ms | 1.4 s |
| 720 minutes stored, 600 requested: `barHistory`, pages of 45 | 0.2 s, 1090 statements | 18.0 s, 148736 statements |
| The same, pages of 500 | 0.17 s | 2.6 s |
| The same: `receipts`, pages of 500 | 28 ms | 1.4 s |
| The same: `capture` | 259 ms | 473 ms |

Accepted for offline development only: verification is bounded at 200000 rows, beyond which a read
answers capacity exceeded. Nothing was measured on a device.

### Added to the mandatory gate before real collection or training

In addition to *Remaining runtime requirements* above, none of it done:

* Trusted integrity references covering receipt content and times, session membership and source,
  dataset membership and detectable deletion (N7, N11, N16, N17).
* No collector deadlock under writer callbacks (N15); non-bar identity conflicts in capture (N2).
* Truthful accounting under JVM errors (N12) and column types in `verifyIntegrity` (N13).
* A read adapter shown to return every row, with a directed test of the traversal count (N18). No
  Android read adapter exists, and the new SQL has not run on Android.
* Verified reads whose cost on a device is measured and acceptable without weakening the boundary.

Publishing this phase moves the published UX/UI from 10/100 to **15/100**. UX-03 remains
disconnected. "Vinculación con Alpaca" remains a future Settings requirement. 3.a.7, UX-04 and
live collection are not started.
