# Phase 3.a.7 — Collector runtime readiness (offline host) + UX-04

**Final independent host audit, 2026-11-30: READY_3A7_R1_HOST_FOUNDATION_TO_PUBLISH.**
See the final audit section at the end. Earlier BLOCKED and implementation-only records remain
historical. Offline host acceptance only; Android runtime, live collection, performance targets,
production trust reference and production clock policy remain unaccepted/pending.

Implementation date: 2026-11-29.
Required published baseline: `cbcd4da492de856c654042f5188bbaafa7521f70`.
Implementation only: no stage, commit or push.
Verdict of the first implementation: see [Validation and verdict](#validation-and-verdict).

**Independent host audit, 2026-11-30: BLOCKED_3A7_HOST_PUBLICATION.** Remediation:
[3.a.7-R1](#3a7-r1--lifecycle-connection-continuity-and-capacity-safety), **not independently
audited**.

This phase builds and tests, **on a desktop host only**, the foundation a later collector would
run on: durable recovery, dataset integrity against a reference kept outside the database,
verified reads that can be shared, an Android read adapter and explicit factories (compiled,
never run), and the readiness card UX-04. Nothing in the application collects, opens or creates
a market database. No provider connection, device, emulator, instrumentation, installation,
installed database, broker call, stream or model training took place.

**The runtime phase is not complete.** Android behaviour, a real trusted time source, an
authenticated reference and device performance are all pending.

## Scope in one table

| Area | State after this phase |
| --- | --- |
| Market Dataset V1 | Unchanged format; stricter reads and conflict refusal (see compatibility) |
| Market Dataset V2 | New, separate, for new disposable databases only |
| Integrity of stored history | V2: checked against an external reference. V1: unchanged limits |
| Recovery after process death | V2 durable path, host verified with simulated crashes |
| Android adapter and factories | Compiled and source-checked; **not executed** |
| Trusted time | Interface and admission rules; **no source ships** |
| Reference authentication | Interface; **no authenticator or key ships** (file permissions only) |
| Real collection | Blocked by the factory for every non-synthetic source |
| UX-04 | In the Market screen; production shows nothing as known; both buttons disabled |
| Room | v9, unchanged |

## Architecture

```
caller thread ──offer──► DurableCollector ──► OfflineCollectorSession (bounded queue, no I/O)
consumer thread ──processBatch──► session ──► DurableEvidenceWriter ──► DurableDataset.commit
                                                                          │ 1. pending ─► reference file
                                                                          │ 2. transaction ─► V2 database
                                                                          │ 3. tail read back
                                                                          │ 4. anchor ─► reference file
                                                                          └ 5. acknowledgement

reader ──► MarketHistoryRepository ──► MarketDatasetReader (read only) + TrustedReadGate
                                        one read transaction: authenticate everything, then select
```

| Package (`core.marketdataset`) | New production files |
| --- | --- |
| `storage` | MarketDatasetSchemaV2 (with the `MarketStorageFormat` choice) |
| `integrity` | FullEnvelope (and ledger), TrustedReference (and codec), ReferenceStore (file store, ownership lock) |
| `durable` | DurableModels, DurableDataset, DurableEvidenceWriter, DurableCollector, LedgerAudit (and read gate), SessionJournal |
| `ingestion` | EvidenceAdmissionRules (admission rules shared by both writers) |
| `collector` | TimeAdmission |
| `readiness` | CollectionReadiness |
| `android` | AndroidMarketReadSource, AndroidDurableDatasetStorage, MarketDatasetRuntimeFactory |
| `ui.dashboard` | VelaCollectionReadinessPresentation, VelaCollectionReadinessSection |

## Threat model and trust boundary

**Not trusted:** the database file, whatever its triggers or constraints say; declared receipt,
availability and event times; provider payloads.

**Trusted:** the owning writer's code; the reference record (changed only by the owner through
the protocol, durable, not restored to an earlier version together with the database); the time
source, once one is configured; the operating system's file access control and locks.

| Event | Detected | How |
| --- | --- | --- |
| Any stored receipt, revision, session, event or lineage value changed | Yes | Row digests recomputed against the ledger, ledger head against the reference |
| Rows or a whole session removed; tail truncated, with or without rewriting the ledger | Yes | Generation row counts, digests, chain head |
| Database replaced by another or by an older one | Yes | Chain head; a shorter ledger reads as rollback |
| Older reference restored over a newer database | Yes | Data beyond the anchor that no pending operation announces |
| Reference missing, damaged or of another dataset | Yes, refused | Never rebuilt from the database |
| Reference restored to an earlier version under an owner or reader that saw the later one | Yes | Reference revision may not go back for that owner or reader |
| **Database and reference restored together to an earlier genuine pair, then opened anew** | **No** | Only a holder of a snapshot from the later state sees `TRUSTED_LINEAGE_MISMATCH` |
| **Reference and database both rewritten by someone who can write the reference** | **No** | Needs a `ReferenceAuthenticator` whose key that party lacks; none ships |
| A second writer that ignores the ownership lock | At the owner's next fenced write or read | `data_version` and ledger tail; the owner halts |
| False but self-consistent evidence handed to the writer | No | The writer is trusted; provider authenticity is not established |
| Physical power loss, storage firmware, rooted device | Not covered | Not tested |

`ReferenceAssurance` states which protection a store has: `FILE_PERMISSIONS_ONLY` (shipped) or
`AUTHENTICATED`. A checksum in the record detects damage and authenticates nothing. The host
tests use a test authenticator; it is not evidence of Android secure storage.

## Market Dataset V2

Separate file `vela_market_dataset_v2.db`, `PRAGMA user_version=2`, format
`VELA_MARKET_DATASET_V2`. Rollback journal (`DELETE`), `synchronous=FULL`, foreign keys and
recursive triggers, as V1. Created only on explicit request on a new path; an existing database
without a reference is never adopted.

| Schema | Tables / indexes / triggers | Fingerprint |
| --- | --- | --- |
| V1 (unchanged) | 7 / 7 / 16 | `a539bc2a020922419c27ae782d8c4bd43f02af4c642b1930dd8c59bc0bea6e47` |
| V2 (new) | 9 / 11 / 21 | `7f5b4907adb87408695a8ec9e206e4f7b377e552b3acf5458cf4a83284b87c99` |

Differences from V1:

- `market_metadata.origin`: `NATIVE` or `V1_IMPORT_EXPERIMENT`.
- `generation` on `ingest_sessions`, `raw_receipts`, `canonical_revisions`, `session_events`:
  the commit that added the row.
- `envelope_fp` on `raw_receipts`, `canonical_revisions`, `session_events`.
- New `session_events` (append only, numbered per session) and `commit_ledger` (one row per
  committed operation, gap-free, `ledger_sequence_guard`).
- Four generation indexes; append-only triggers on every table.

Evidence versions are unchanged: `DatasetSchemaVersion`, `ParserVersion` and
`CanonicalizationVersion` stay 1, and content, receipt, revision and snapshot fingerprints are
computed as before. Quality policy moves to **V5**.

| Versioned contract | Identifier |
| --- | --- |
| Row envelope | `full-envelope-v2` |
| Ledger chain | `ledger-v1` (content digest `ledger-content-v1`) |
| Reference record | `VELA_TRUSTED_REFERENCE_V1` |
| Session scope record | `scope-v1` |
| Session diagnostics record | `durable-diagnostics-v1` |

### Full-envelope integrity

Three receipt identities exist and none replaces another:

| Identity | Covers | Purpose |
| --- | --- | --- |
| Content fingerprint (domain, unchanged) | Provider evidence without receipt clocks or position | Recognize repeats |
| Receipt identity (domain, unchanged) | Session and sequence | Name a receipt |
| Envelope digest (new) | Dataset id, source, instrument, type, event, received and available times, session, sequence, schema and parser versions, provider id and identity, exact payload text | Detect any change |

Revision, session and session-event rows have their own digests. Every field is framed with its
byte length; numbers stay the exact text received. A digest authenticates nothing alone: it
enters the ledger, and the ledger is worth what the reference holding its head is worth.

### Reference lifecycle

1. Creation writes the reference first (revision 1, genesis head), then the database. An
   interrupted creation can be completed only while the reference is still revision 1.
2. Opening for writing takes the lock, increments the owner count and audits the whole dataset.
3. Each commit replaces it twice (pending, then anchor). Replacement is: staged file, forced to
   storage, atomic rename, read back.
4. A review requirement is recorded in it and cleared only by `acknowledgeReview()` on a dataset
   that verifies with nothing open.
5. Nothing deletes it. A missing or unreadable reference makes the dataset unusable; there is no
   reset operation.

## Commit protocol and crash consistency

The database and the reference share no transaction. Order, each step durable before the next:

1. Record the operation (identity, target anchor, exact row digests, first sequence) as pending
   in the reference.
2. One immediate database transaction: check that no other connection committed since the last
   verification and that the ledger ends at the anchor; add the rows and the ledger entry.
3. Read the new ledger tail back.
4. Replace the reference: new anchor, pending cleared.
5. Acknowledge.

A pending operation is cleared without reconciliation only after a **confirmed** rollback: the
failure was raised before `COMMIT`, and either SQLite reported busy or the ledger reads back
unchanged. A missing acknowledgement is never read as a rollback. Nothing is retried.

### Crash-state matrix (host, simulated)

A crash is an `Error` at the point, after which the reference refuses further writes and every
object is closed. It is not a process kill or a power loss.

| Interrupted at | Pending after restart | Stored | State on reopen | Reconciliation |
| --- | --- | --- | --- | --- |
| Before pending | No | No | Open session: recovery | Nothing pending |
| After pending | Yes | No | Unresolved | Confirmed not committed |
| Before transaction | Yes | No | Unresolved | Confirmed not committed |
| During transaction | Yes | No (rolled back) | Unresolved | Confirmed not committed |
| After commit | Yes | Yes | Unresolved | Confirmed committed |
| Before anchor | Yes | Yes | Unresolved | Confirmed committed |
| After anchor | No | Yes | Open session: recovery | Nothing pending |

Also covered: interrupted reference replacement (before the rename), reference not writable
before the operation, reference advance unconfirmed, lost commit acknowledgement, failed
statement, busy database before the write and during reconciliation, a pending operation the
storage contradicts. In every case reads and writes are refused while an operation is
unresolved, and no count is reported (`null`, not zero).

### Reconciliation

`reconcile()` changes nothing. Inside one transaction it audits the whole dataset against the
reference, then checks the pending operation on its own facts: content digest, receipt range,
exact envelope digests, generation and high water when applied; no receipt at those positions
when not. Outcomes: `NOTHING_PENDING`, `CONFIRMED_COMMITTED`, `CONFIRMED_NOT_COMMITTED`,
`STILL_UNRESOLVED` (unreadable, for example busy), `INTEGRITY_FAILURE`.

`resolve(report)` is the deliberate continuation: it reconciles again, refuses if anything
differs from the report, and only advances the anchor or drops the pending operation. It never
rewrites, deletes or fabricates evidence. Sessions the owner was collecting are not resumed.

## Durable sessions and recovery

Session events: `STARTED` (with scope, admission and quality policy versions, predecessor),
`ACTIVATED`, `CONNECTION_LOST`, `CONNECTION_RECOVERED`, `CHECKPOINT`, and terminal `STOPPED`,
`FAILED`, `INTERRUPTED`, `ROTATED`. Receipts and sequences come from committed rows.

| Dataset state | Meaning | Permits a new session |
| --- | --- | --- |
| `READY` | Verified, nothing unresolved | Yes |
| `OPEN_SESSIONS` | A session never ended | No: `recoverInterruptedSessions` first |
| `UNRESOLVED_OPERATION` | A write is pending or this owner lost certainty | No: reconcile and resolve |
| `REVIEW_REQUIRED` | Processing failed closed. The ownership and integrity review reasons are reserved and never recorded (N23, corrected in R1) | No: recover, then acknowledge |
| `INTEGRITY_VIOLATION` | Data differs from the trusted history | No: nothing here repairs it |
| `CLOSED` | Owner released | — |

A restart never turns uncertainty into health. Recovery records `INTERRUPTED`; the identity is
terminal and cannot start again. Nothing starts automatically.

## Cross-writer ownership

One owner per dataset: an operating system file lock beside the reference plus a process-wide
registry. A second owner gets `OWNED_ELSEWHERE` without waiting. One collection can be open at a
time whatever starts it. Tested on the host: two owners, 40 rounds of concurrent openers, a
second JVM process holding the lock, concurrent starts through several collectors, a foreign
connection committing (with and without changing rows), busy database, reopen.

**Runtime gate:** the lock excludes only writers that ask for it, and multi-process exclusion
has not been verified on Android.

## Trusted clock admission

`TimeAdmission` combines an injected `TrustedTimeSource` sample with an injected elapsed clock
and a `ClockAdmissionPolicy`. It refuses and never rewrites, clamps or replaces a time. The
device wall clock is never read.

Refused when: no sample; sample older than the allowed age or more uncertain than allowed;
elapsed clock regression; receipt or availability further ahead than allowed; receipt older than
allowed on arrival; event time further ahead than allowed. An old event time is ordinary data.
Evidence is judged again when written, without judging queue age.

**Unresolved production inputs, all blocking real collection:**

1. A time source the application does not set, with a stated uncertainty. None ships.
2. Approved values for: declared-ahead, receipt-behind, event-ahead, sample age, uncertainty,
   and a policy version. The type has no defaults; the host tests use test values only.

## Durable diagnostics and quality

Per session: exact counters (offered, committed, control, rejected, overflow, discarded,
outside collection, accepted receipts, interruptions, provider errors, unrecorded events,
reconciliation, unconfirmed, aborted, pending), typed reason counts, and flags for truncated
detail, unconfirmed persistence and aborted processing. Written as a checkpoint whenever
something other than a clean commit changed, and at the end of the session. No payload,
credential or account data. At most 8192 characters per record.

`DurableSessionRecord` separates exact facts (committed rows), recorded diagnostics (possibly
only up to the last checkpoint) and unavailable information (`null`). Its quality is
`REVIEW_REQUIRED`, `PROBLEMS_RECORDED`, `NO_DATA` or `RECORDED_WITHOUT_PROBLEMS`; it always
lists that coverage and provider completeness are not durable facts and that nothing authorizes
trading or training. A process that dies leaves only its checkpoints: later counts are unknown.

**Quality policy V5** (in-memory reports): a session whose processing failed closed is
`UNKNOWN` with no counts or coverage; refusals by trusted time are typed
(`TRUSTED_TIME_UNAVAILABLE`, `RECEIPT_TIME_NOT_ADMITTED`, `AVAILABILITY_TIME_NOT_ADMITTED`,
`EVENT_TIME_NOT_ADMITTED`, `CLOCK_NOT_ADMITTED`).

## Collection pipeline

| Bound | Offline V1 path (unchanged) | Durable path (default / maximum) |
| --- | ---: | ---: |
| Queued frames | 64 | 256 / 512 |
| Queued characters | 262144 | 1048576 / 1048576 |
| Recorded events per session | 4096 | 8192 / 16384 |
| Accepted receipts per session | 4096 | 16384 / 32768 |
| Frames per batch / receipts per commit | 1 frame | 256 / 500 |
| Rotation to a new session (events / receipts) | none | 7000 / 8000 |

- `offer` never waits for storage. A delivery that cannot be queued is refused with a typed
  status and counted. Queued is not an acknowledgement.
- Accepted deliveries of a batch commit together or not at all; one unknown commit makes every
  one of them unconfirmed.
- A delivery whose decision depends on candidates not yet committed waits for the next batch, so
  batched decisions equal one-by-one decisions (40 seeds compared).
- A nearly full session is continued as `id~n`. Changed in R1: the old one writes what it
  holds first, then one operation records its end and the new session, and only then does input
  move. Memory holds at most two sessions' records.
- Session and offline collector calls hold no lock across writer or clock calls and none waits
  for another.
- Durable collector: at most one consumer call (`start`, `processBatch`, `stop`, `interrupt`,
  `recover`) runs at a time; a second one, from any thread, answers busy at once. Changed in
  R1: a stop or interrupt made then is carried out by the call in progress, and connection
  changes never write on the caller's thread (see the R1 lifecycle contract). The writer reads
  trusted time before it holds the dataset or a transaction.
- Not covered: a reference store or `ReferenceAuthenticator` is called while the dataset is
  held and must not call back.
- No thread, service, socket or timer exists. The caller supplies the consumer thread.

### Scalable ingestion

The durable writer remembers nothing between batches. It loads each touched minute's committed
receipts and revisions inside a fenced transaction and requires the stored revisions to equal
their replay. A minute beyond 512 receipts is refused (`BAR_HISTORY_CAPACITY`), never truncated.
Availability may not precede anything committed in the dataset. The 4096-bar lifetime limit
remains only in the offline V1 writer.

### Verified reads and snapshots

- Every V2 read authenticates the whole dataset inside its read transaction. A reader is refused
  while any operation is pending, including one in flight: retry later.
- `MarketHistoryRepository.verified { }` verifies once for many reads in **one** read
  transaction. It is bound to that transaction, the dataset identity and, for V2, the
  authenticated generation (`trustedState`). It expires with the block; its cursors work only
  inside it; nothing verified is reused by a later call or context. No verification was removed
  and no count-only proof added.
- Holding a read transaction blocks writers (rollback journal). **A read that outlasts the
  writer's busy timeout costs data or a stop** (both demonstrated on the host): already open
  when a batch starts, the batch is refused `STORAGE_BUSY`, nothing is stored and its deliveries
  are lost unless redelivered; admitted between planning and the commit record, the commit is
  `UNCONFIRMED` and collection stops until reconciliation and recovery. Every V2 read
  authenticates the whole dataset, so reads get longer as it grows. Nothing in the application
  reads during collection today; this must be resolved before real collection.
- A write-ahead-log database is refused by the V2 read gate; adopting WAL would need a
  different design.
- `receipts` and `barHistory` are `BOUNDS_ONLY`; `capture`, `load` and `verifiedReceipts` are
  `VERIFIED_SNAPSHOT`. `appendedSince(snapshot)` states whether later commits exist. Appends do
  not invalidate a snapshot; a change to its content or, in V2, to its trusted lineage refuses it.
- V1 snapshot manifests are unchanged.

## Compatibility with V1 and with published behaviour

| Item | Behaviour |
| --- | --- |
| V1 schema, fingerprint, Android V1 factory | Unchanged |
| V1 reading and snapshot manifests | Unchanged, except the two refusals below |
| Capture, paged receipt and bar reads, load | **Now refuse** a provider identity with two contents (N2); previously `Complete` |
| `verifyIntegrity` and writer reads | **Now strict** about storage class, encoding, size and domain (N13) |
| Non-UTF-8 database | The writer now refuses it as the reader already did |
| Collector calls during a write | **Contract changed:** they answer at once instead of waiting |
| `interrupt` or `fail` while a delivery is being inspected | **Contract changed:** the delivery is discarded and never written; before, the call waited and the delivery was written first |
| V1 reader on V2, V2 reader or store on V1 | `UNSUPPORTED_SCHEMA`; no digest of V2 authenticates V1 |
| Promotion of V1 to V2 | None. No automatic migration, no legacy `market_bars_1m` import |

**Migration feasibility (test-only experiment, no production path).** A verified snapshot of a
disposable V1 database imports into a new V2 dataset with origin `V1_IMPORT_EXPERIMENT`:
content, times and sequences are preserved and compared; the result accepts no collection and is
marked ineligible for live use and learning. An interrupted import stays pending and is not
resumed as complete. Because V1 cannot show its times were genuine, an altered source imports
with those alterations: import can never create trust. A production migration needs its own
authorization and design.

### Changed existing tests

| Test | Change |
| --- | --- |
| CollectorConcurrencyTest | "waits for the outcome" became "answers at once and changes nothing unsafe" |
| CollectorFixtures | The balance also counts aborted deliveries |
| CollectorIsolationTest, MarketHistoryIsolationTest, MarketStorageIsolationTest, DatasetIngestionIsolationTest, MarketDatasetIsolationTest | New files, packages and consumers allowed explicitly |
| DatasetQualityEvaluatorTest | Policy version 5 |
| StrictIdentityTest | UTF-16 databases are built with raw SQL; the writer refuses them too |

## Disposition of earlier findings

| ID | Finding | Disposition in 3.a.7 |
| --- | --- | --- |
| N2 | Capture accepted conflicting provider identities of quotes and trades | **Resolved** for V1 and V2: capture, pinned reads, load and sweep refuse the scope. Equal content, distinct receipt positions and events without provider id are not conflicts; no id is invented. More conflicting rows than one query holds refuses |
| N7 | Altered receipt or availability times of uncited receipts undetected | **Resolved in V2** (25 of 25 alterations refused by the envelope and reference). **V1 unchanged and unresolved by design** |
| N8–N10 | | Preserved (existing regressions pass) |
| N11 | A removed session was invisible | **Resolved in V2**; V1 unchanged |
| N12 | A JVM error in inspection could end in a healthy report | **Resolved:** fail closed without allocating, barrier, deliveries counted as aborted, report `UNKNOWN`, and on the durable path a review requirement that survives restart. The error still reaches the caller; continuation is not assumed safe |
| N13 | `verifyIntegrity` accepted BLOB identities | **Resolved:** strict storage class, encoding, text, size and domain checks; no BLOB to text conversion; valid Unicode including U+FFFD accepted |
| N14 | | Addressed earlier; unchanged |
| N15 | Collector deadlock when a writer calls back | **Resolved:** no lock held across writer or clock calls; callbacks into `start`, `state`, `sessions`, `reconciliationBarrier` and `stop`, same and other thread, complete. The durable path answers busy instead of waiting, tested with a clock calling back from another thread |
| N16 | Tail, correction removal and uncited rewrites undetected | **Resolved in V2**, also with fingerprints and ledger recomputed; V1 unchanged, and its bounds reads are now labelled `BOUNDS_ONLY` |
| N17 | Source of an empty session could change | **Resolved in V2** (session digest); V1 unchanged |
| N18 | No test for the traversal row count | **Resolved:** directed row-losing source; removing only that comparison fails by assertion. The unreachable listing guard stays |
| B1–B7, N3–N6 | | Preserved: published regressions pass unchanged except as listed above |

**V1 gate:** N7, N11, N16 and N17 remain true of V1 data. Before any real data or training, use
a V2 dataset with an authenticated reference, or treat V1 as unauthenticated.

## Android adapter and factories (not executed)

- `AndroidMarketReadSource`: `OPEN_READONLY` without create; a missing path stays missing;
  corruption handler that preserves the file; refuses write-ahead logging; only `SELECT` and
  `PRAGMA`; text arguments; strict values (a float or blob is a typed failure); at most 4096 rows
  per query; one read transaction through `SAVEPOINT` / `RELEASE`.
- `AndroidDurableDatasetStorage`: V2 writer with the published durability settings; creates
  only on request. `AndroidElapsedClock` uses `elapsedRealtimeNanos`.
- `MarketDatasetRuntimeFactory`: `openLegacyHistory`, `openHistory`, `createCollector`. The
  reference lives under `noBackupFilesDir`. **Every non-synthetic source is blocked**
  (`REAL_COLLECTION_NOT_APPROVED`, `ANDROID_RUNTIME_NOT_VALIDATED`,
  `REFERENCE_NOT_AUTHENTICATED`); synthetic ones need a supplied admission. Obtaining a database
  path may create the application's empty databases directory; no database file is created by a
  read.
- No call site exists outside the dataset package (enforced by a source test). No manifest,
  startup, screen, service or navigation change. No broker transport. Execution modes are
  untouched: Read Only does not execute, Auto Paper stays off, REAL stays locked.

**To validate on a device:** that `SAVEPOINT` keeps one view on one connection for a read-only
database; behaviour of the read-only open, `PRAGMA` queries and large text with Android cursor
windows; busy mapping; file lock and atomic rename on the device file system.

## Host performance

**Desktop host measurements with synthetic fixtures. They are not device results and say
nothing about whether a device meets any target.**

Host: Intel i5-12400F (6 cores, 12 threads), 15.8 GB RAM, Windows 11 Pro build 26300, NVMe
SSD, JDK 21.0.10, sqlite-jdbc 3.41.2.2 (no prepared statement cache), unit-test JVM of the
project (384 MB heap, serial GC), one run each, nothing else building. The probes are in the
evidence folder (`probes/perf`); the published baseline ran the same probe files where its API
allows.

### Same V1 workloads, before and after

Offline collector, 80 receipts per frame and transaction, 8000 receipts in two sessions after
20 warm-up frames. Time per frame:

| Workload | Published p50 / p95 | Rows/s | Candidate p50 / p95 | Rows/s | Bytes/row (both) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Quotes | 30.2 / 42.9 ms | 2512 | 27.0 / 31.9 ms | 2861 | 753 |
| Minute bars | 86.0 / 102.6 ms | 947 | **135.1 / 151.0 ms** | **597** | 1840 |

**Bar writing is 1.6 times slower than published.** The cause is the strict reads required for
N13: each is a long statement that this host driver compiles on every use. A first candidate
measurement showed 2.0× (bars) and 1.9× (quotes); asking whether a row exists before reading it
exactly removed that for quotes. Android caches compiled statements, so its cost is unknown.

Verified reads of the previous audit's workloads (V1, one call per page):

| Workload | Published | Candidate | Candidate in one `verified` context |
| --- | ---: | ---: | ---: |
| 700 sessions with a receipt, pages of 20 | 1442 ms, 50225 statements | 1414 ms, 50225 | 49 ms, 1707 |
| 720 minutes, bar history pages of 45 | 17706 ms, 148736 statements | 17250 ms, 148750 | 1642 ms, 13712 |
| 720 minutes, bar history pages of 500 | 2539 ms | 2520 ms | 1314 ms |
| 720 minutes, receipt pages of 500 | 1329 ms | 1294 ms | — |
| 720 minutes, capture / load | 460 / 34 ms | 463 / 36 ms | — |

One call per page costs what it cost before; the context is what removes the repetition, with
the same answers.

### Durable V2 writing

Batches of 500 deliveries, one frame each, processed by one call (validation, minute loading,
transaction and both reference writes):

| Workload | Measured batches (warm-up) | Call p50 / p95 / max | Commit p50 / p95 | Rows/s | Bytes/row |
| --- | ---: | ---: | ---: | ---: | ---: |
| Quotes, 22000 rows | 40 (4) | 131 / **151** / 183 ms | 116 / 131 ms | 3762 | 770 |
| Minute bars, 9000 rows | 16 (2) | 350 / **417** / 417 ms | 308 / 376 ms | 1382 | 2116 |

Paced runs, 5 s warm-up, offers from one thread, consumption from another:

| Run | Offered = stored | Refused | Peak queue | Batch p50 / p95 / max | Offer p99 | Peak heap | Bytes/row |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 symbol, 30/s, 30 s | 1049 | 0 | 2 of 256 | 21 / 23 / 53 ms | 0.005 ms | 85 MB | 1347 |
| 32 symbols, 960/s, 60 s, default bounds | 62397 | 0 | 147 of 256 | 30 / 33 / 123 ms | 0.003 ms | 105 MB | 829 |
| 32 symbols, 960/s, 60 s, largest bounds | 62398 | 0 | 138 of 512 | 31 / 35 / 112 ms | 0.003 ms | 97 MB | 820 |

Every offer was committed or refused with a typed status; none was unaccounted for. Overflow
under a deliberately slow writer is covered by the tests (explicit refusals, all counted).

### Authenticated read cost (V2)

| Stored data | Read | Time |
| --- | --- | ---: |
| 22000 quote receipts | `sessions()`, each call | 1.8 s |
| 22000 quote receipts | five calls in one context | 1.8 s |
| 9000 bar receipts | `sessions()`, each call | 6.9–7.1 s |
| 720 minute bars | capture / load | 0.79 / 0.36 s |
| 720 minute bars | bar history, pages of 45, one call per page | 28.6 s |
| 720 minute bars | the same in one context | 2.2 s |

### Against the proposed targets, on this host

| Target | Host observation |
| --- | --- |
| 30 quotes/s per symbol | Sustained for 32 symbols for 60 s. **Not shown for a session or a day** |
| p95 500-row batch ≤ 100 ms | **Not met:** 151 ms quotes, 417 ms bars |
| Non-blocking hand-off | Offer p99 at most 0.005 ms in the paced runs |
| Bounded memory | Peak heap at most 105 MB in these runs |
| Recorded size per row | About 770–830 bytes per quote, 2100 per bar |
| Zero silent loss | Held in every run |

**Growth (arithmetic, not measured):** 30 quotes/s over a 6.5 hour session is about 702000 rows
per symbol, roughly 0.54 GB at 770 bytes per row; at the measured rate an authenticated read of
that many quote rows would take about a minute. The current design **does not scale to a real
collection day**: retention, partitioning or incremental verification must be designed first.

## Device performance acceptance (pending)

Proposed targets, **none measured on a device**: 30 quotes per second per subscribed symbol;
p95 commit of a 500-row batch ≤ 100 ms; non-blocking hand-off; bounded memory; recorded bytes
per row and per day; zero silent loss. The prepared instrumentation measures the first four and
bytes per row. An emulator result is not a physical-device result.

## UX-04 — Recolección de datos

A card in the existing Market screen, above the history section. No destination, theme or
navigation change.

- Status: "Sin iniciar", "Preparando la recolección", "Recolección activa", "Recolección
  detenida" or "La recolección requiere revisión".
- Fields: "Última información recibida", "Datos almacenados", "Recuperación tras reinicio",
  "Integridad de los datos"; unknown reads "No disponible", never zero.
- One next safe step; start and stop buttons with the reason when disabled; unresolved
  persistence explained in words; no hashes, SQL or codes.
- `CollectionReadiness` and `VelaCollectionReadinessPresentation` are pure mappers.
- **The app shows:** "Sin iniciar", every field "No disponible", both buttons disabled. It
  observes no collector, so it claims neither activity nor verification.
- Simulated states come only from test fixtures and are labelled as simulations.
- Host state and source tests only: rendering, small screens, font scale and TalkBack are
  **not verified**.

`UX_UI_PUBLISHED=15/100` (unchanged). `UX_UI_CANDIDATE=20/100`.

Retained future requirement, untouched: Settings "Vinculación con Alpaca" (credentials, status,
verification, Paper/Real). No credential or Settings change; no automatic REAL unlock.

## Decisions and trade-offs

| Decision | Alternative | Why, and cost |
| --- | --- | --- |
| Session journal inside the V2 database | Separate journal database (the 3.a.5 proposal) | Evidence and journal commit in one transaction under one ledger and anchor. Cost: schema V2 carries both |
| Reference in a file outside the database | Value inside the database; Keystore-backed store | A value in the same file proves nothing. Keystore authentication is an owner decision still open |
| Reads refused while an operation is pending | Read the last anchored state | Never answers over an unresolved state. Cost: readers retry during writes |
| Whole-dataset audit per read or context | Cached or incremental verification | No stale proof. Cost grows linearly with the dataset (see performance) |
| Rollback journal required | WAL for concurrent reads | Audit and selection see one state. Cost: readers block writers |
| Batched commits of up to 500 receipts | One frame per transaction | Throughput. Cost: one unknown commit affects the whole batch |
| Session rotation | Unbounded session records | Bounded memory. Cost: one run appears as several sessions |
| Time source and policy without defaults | Device clock with defaults | A default would be an unapproved production tolerance |
| V1 left as it is | In-place upgrade or authentication of V1 | No new digest can authenticate old data; no installed database is touched |

## Test, mutation and static evidence

Offline host only, in disposable checkouts of the published baseline plus exactly the phase
files (no showcase files, assistant settings or local configuration). Scripts, logs and XML:
`C:\Android\audits\phase-3a7-implementation-20261129`.

### Tests on the final sources

| Run | Suites | Tests | Failures, errors, skipped |
| --- | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 185 | 3125 | 0 |
| Full Release, `--rerun-tasks`, after Debug | 185 | 3125 | 0 |
| Published baseline Debug, run in this phase | 165 | 2967 | 0 |

All 2967 published case names are present in both variants except one, deliberately renamed
(CollectorConcurrencyTest, above); 159 names are new, 158 net. Release names were compared with
the published 3.a.6 audit run. Debug and Release differ only in three demo-gate cases.

Dataset and UX groups in each variant (948 tests, 0 failures), counted from the final full
runs: history 170, collector 183, ingestion 197, domain 102, storage 81, durable 73, quality
62, integrity 12, Android adapter contract 4, UX-01 4, UX-02 23, UX-03 24, UX-04 13. A
separately filtered run of the same selection (948 per variant, 0 failures) preceded the last
changes, which touched only the body of one test (the M14 regression).

### Directed evidence

| Area | Result |
| --- | --- |
| N7 timestamp alterations on V2 | 25 of 25 refused |
| Crash points | All 7 recover; unresolved state never reads healthy |
| Seeded faults | 60 seeds, 170 simulated crashes: 68 committed and 102 absent by reconciliation, 1045 acknowledged, storage equal to both |
| Batched against one-by-one decisions | 40 seeds, 1143 committed and 1161 refused, equal |
| Clock admission | Exact bounds; stale, uncertain and missing time admit nothing; a far future receipt or event poisons no later input |
| N12 | A `StackOverflowError` during inspection leaves the report `UNKNOWN`, and reaches the caller |
| N15 | Callbacks from the writer, from inspection, start, completion and clock, same and other thread: no wait |
| Second process holding the ownership lock | Refused |

### Earlier audit probes (not counted in the totals)

Run unchanged on the candidate: the final 3.a.6 audit probes, its row-loss probe and the
earlier final-audit probes with the N7 scope probe. **Two cases failed, both because they
require a call to wait for another call in progress** (the behaviour behind N15). An adapted copy,
which requires an answer without waiting and keeps every safety assertion, passed 5 of 5; for
`interrupt` and `fail` during inspection it expects no write at all. Everything else passed.
The completeness matrix (3672 changes), pinned-read stability (48 seeds, 6115 checks, 0 wrong)
and inspection fuzz (80028 inputs) gave results identical to the published audit's. The V1 N7
probe still measures 10 detected and 15 undetected, as expected for V1.

### Mutations

Disposable checkout, one at a time, original bytes restored and compared. Detected means at
least one assertion failure; compile errors, timeouts and memory failures do not count. The
unchanged control passed (97 tests).

| ID | Disabled or broken rule | Result | Failing by assertion |
| --- | --- | --- | ---: |
| M01 | Envelope ignores event, receipt and availability times | Detected | 3 |
| M02 | Reference head not compared | Detected | 4 |
| M03 | A generation missing a session is skipped | **Survived**: the same session's other generations still miss rows | 0 |
| M03b | Rows missing from a generation are ignored | Detected | 2 |
| M04 | A ledger ending before the reference is accepted | Detected | 3 |
| M05 | A pending operation forgotten on reopen | Detected | 9 |
| M06 | An unsettled operation clears its pending record | Detected | 2 |
| M07 | Unconfirmed commit treated as rollback | Detected | 1 |
| M08 | Ownership lock excludes nobody | Detected | 2 |
| M09 | Future declared and event times admitted | Detected | 3 |
| M10 | Provider conflicts omitted from reads | Detected | 5 |
| M11 | Fatal inspection not recorded as aborted | Detected | 2 |
| M12a | Writer identity lookups skip the storage class check | Detected | 1 |
| M12b | Exact reads do not require text storage | Detected | 1 |
| M13 | Traversal row count not compared (N18) | Detected | 2 |
| M14 | A verification reused by a later context | Detected after strengthening the test | 1 |
| M15 | Durable writer asks the clock inside the transaction | Detected | 1 |

M14 survived twice against the first versions of its regression, whose damage was also caught
by the per-call prefix check or by reading the page; the final test damages a revision outside
the requested page.

### Static and build checks

| Check | Result |
| --- | --- |
| Safety scan (candidate, published baseline, working tree) | `allowed_phase2v_submit=11 suspicious=0 forbidden=0` in each |
| lintDebug and lintRelease, candidate against baseline | Each tree: 1 error (`NewApi`, `core/Symbols.kt:40`), 14 warnings, 1 information; 0 added, 0 removed; no new suppression. **Global lint is not green** |
| `git diff --check`; whitespace and final newline of all phase files | Clean |
| Android tests | Compiled. App and test APK assembled in a clean checkout through `phase-3a7-runtime.init.gradle`; the decoded test APK declares exactly one instrumentation (`Phase3a7Runner`); app credential fields empty, manual Paper submit compiled false. The script rejected a first, mis-escaped settings file. **Nothing was installed or executed** |
| Published contracts | V1 schema fingerprint unchanged; Room v9; no build, dependency, manifest or migration change |

APK SHA-256 of that build (test only, to be rebuilt and rechecked before any execution): app
`0CED67284A86B224F378A2940984551B2EB85DADBB18BD1588C02E475B96F4A4`, test
`D5E1308333FCE575D39A092E9ED9A79452C59EFC7F963DA47A75A639CD6717D8`.

### Failures found during validation

| Found | Cause | Action |
| --- | --- | --- |
| First full Release run: 1 failure in a randomized concurrency test | Its coverage threshold (more than 100 latched collectors) had a 4–13 % margin because calls no longer wait; the run reached 98 with 0 violations | Actions per thread doubled, threshold and invariants unchanged; five repeated Release runs reached 190–200 |
| Host measurement: V1 writing 2× slower than published | Strict reads compiled for rows that do not exist | Existence asked first with the same condition; figures above |
| Review: durable collector held locks while asking the clock | N15 on the new path | Non-waiting consumer calls; clock read before the transaction; regression added |
| Review: a read overlapping a write | SQLite behaviour | Documented and demonstrated as a limitation |
| Mutation M14 | Weak regression | Regression strengthened |

All full and targeted figures above come from runs after these changes.

## Limitations

- Everything ran on a desktop JVM with SQLite JDBC. **Nothing ran on Android.**
- Crashes are simulated inside one process; no process kill, power loss or full disk.
- The file reference is protected by permissions only; restoring reference and database
  together is undetectable across restarts.
- No trusted time source, approved tolerance, authenticator or provider connection exists.
- Verification cost grows with the whole dataset; there is no retention, partition or
  incremental verification. The ledger is refused beyond 1,000,000 generations; since R1 the
  writer stops before that and before the history-read bounds.
- Long reads and writes contend: see the busy and unconfirmed cases under verified reads.
- Gaps and per-symbol coverage are not durable.
- The provider parser still accepts only the V1 field subset; full provider quotes and trades
  with exchange, condition or tape fields are quarantined.
- No recovery, reconciliation or review has a user interface.

## Runtime acceptance plan (prepared, **not run**, needs separate approval)

Scope: AVD `VELA_Runtime_API34`, serial `emulator-5554`, SDK `C:\Android\Sdk`. Not
`VELA_Lite`. Only disposable databases in the test's own directory under the application cache.
No installed operational database, wipe, uninstall, emulator snapshot change or system-clock
change.

1. Obtain the owner's explicit approval naming this plan. Preparation grants none.
2. Build from a clean detached checkout (no showcase files) with a `local.properties` holding
   only `sdk.dir` and `MANUAL_PAPER_SUBMIT_COMPILED=false`:
   `:app:assembleDebug :app:assembleDebugAndroidTest --init-script app/src/androidTest/phase-3a7-runtime.init.gradle --offline`.
3. Verify the decoded test APK declares exactly one instrumentation, `Phase3a7Runner`; the app
   has empty credential fields and manual Paper submit compiled false; record hashes and signer.
4. Confirm device identity and API level; stop both packages; record the network state; isolate
   it fully (radios and virtual Ethernet, IPv4 and IPv6 egress rules); demonstrate isolation or
   stop.
5. Require signature compatibility and a data-preserving install; otherwise stop.
6. Run exactly one class per invocation, each with `-e vela3a7Authorization
   PHASE_3A7_RUNTIME_EXPLICITLY_AUTHORIZED`, runner
   `com.vela.android.lab.test/com.vela.android.lab.core.marketdataset.runtime.phase3a7.Phase3a7Runner`,
   classes `...phase3a7.Phase3a7StorageRuntimeTest`, then `Phase3a7DurableRuntimeTest`, then
   `Phase3a7PerformanceRuntimeTest`. No automatic retry.
7. Archive raw output, per-case results, printed `PHASE_3A7_*` measurements and cleanup checks.
8. UX-01 to UX-04 rendering (collapsed and expanded, narrow screen, large font, TalkBack) is a
   manual check on the same build; launching the application UI needs its own line in the
   approval.
9. Stop both packages, restore the network, report failures as they are.

| Prepared class | Cases | Covers |
| --- | ---: | --- |
| Phase3a7StorageRuntimeTest | 7 | Missing path, V1 reads and sweep, write refusal, strict decoding, large text, read isolation, V2 open and V1 refusal |
| Phase3a7DurableRuntimeTest | 9 | Collection and replay, external alteration, every protocol interruption, second owner, busy database, reference replacement; added in R1: stop and interrupt during a move, a lost connection across a move, the writer at a lowered verifier limit |
| Phase3a7PerformanceRuntimeTest | 3 | Batch latency and bytes per row, non-blocking hand-off, verified read cost |

Not covered by the plan: physical devices, API 29–33, process kill and power loss, a second
Android process, real time sources, provider data. Process-kill recovery should be added before
real collection.

## Files

74 paths: 28 modified and 46 new. Production paths are under
`android/app/src/main/kotlin/com/vela/android/lab/`, tests under
`android/app/src/test/kotlin/com/vela/android/lab/`.

| Kind | Files |
| --- | --- |
| New production (18) | `core/marketdataset/`: `android/{AndroidMarketReadSource, AndroidDurableDatasetStorage, MarketDatasetRuntimeFactory}`, `collector/TimeAdmission`, `durable/{DurableModels, DurableDataset, DurableEvidenceWriter, DurableCollector, LedgerAudit, SessionJournal}`, `ingestion/EvidenceAdmissionRules`, `integrity/{FullEnvelope, TrustedReference, ReferenceStore}`, `readiness/CollectionReadiness`, `storage/MarketDatasetSchemaV2`; `ui/dashboard/{VelaCollectionReadinessPresentation, VelaCollectionReadinessSection}` |
| Modified production (19) | `core/marketdataset/`: `collector/{CollectorModels, OfflineCollectorSession, OfflineMarketCollector}`, `history/{HistoryModels, MarketHistoryRepository, MarketSnapshot, SemanticIntegritySweep, SnapshotHistory, VerifiedScope}`, `ingestion/{StoreBackedEvidenceWriter, ValidatedEvidenceWriter}`, `quality/{DatasetQualityEvaluator, DatasetQualityReport, SessionObservations}`, `storage/{AndroidMarketDatasetDatabase, MarketDatasetReader, MarketDatasetStore}`; `ui/dashboard/{VelaDashboardSections, VelaDataQualityPresentation}` |
| New unit tests (21) | `core/marketdataset/`: `android/AndroidRuntimeAdapterContractTest`, `collector/{BatchCollectionTest, ClockAdmissionTest, CollectorCallbackTest, ProcessingAbortTest}`, `durable/{CrashProtocolTest, CrossWriterTest, DurableCollectorTest, DurableFixtures, DurableHistoryTest, DurableIsolationTest, DurableRandomizedFaultTest, TrustedIntegrityTest, V1ImportExperimentTest}`, `history/{ProviderConflictTest, TraversalCountTest, VerifiedContextTest}`, `integrity/{FullEnvelopeTest, TrustedReferenceTest}`, `storage/StrictStorageDecodingTest`; `ui/dashboard/VelaCollectionReadinessTest` |
| Modified unit tests (9) | `core/marketdataset/`: `collector/{CollectorConcurrencyTest, CollectorFixtures, CollectorIsolationTest}`, `domain/MarketDatasetIsolationTest`, `history/{MarketHistoryIsolationTest, StrictIdentityTest}`, `ingestion/DatasetIngestionIsolationTest`, `quality/DatasetQualityEvaluatorTest`, `storage/MarketStorageIsolationTest` |
| New Android tests (6, compiled only) | `android/app/src/androidTest/`: `phase-3a7-runtime.init.gradle`, `phase-3a7/AndroidManifest.xml`, `kotlin/.../marketdataset/runtime/phase3a7/{Phase3a7Harness, Phase3a7StorageRuntimeTest, Phase3a7DurableRuntimeTest, Phase3a7PerformanceRuntimeTest}` |
| Documentation (1) | `docs/phase-3a7-collector-runtime-readiness.md` |

No build script, dependency, application manifest, default test manifest, Room schema or
migration changed.

## Validation and verdict

**PASS_3A7_RUNTIME_READINESS_IMPLEMENTED_HOST**

The offline host requirements of this phase are implemented and pass. This is the implementer's
validation, **not an independent audit and not publication approval**. It is not runtime
acceptance: Android verification, a trusted time source, reference authentication and device
performance are pending.

Open before any real collection, whatever the audit decides:

1. Nothing has run on Android.
2. No trusted time source, approved tolerances or reference authenticator.
3. The 100 ms batch target is not met on the host, and whole-dataset verification does not
   scale to a collection day.
4. Reads and writes contend (refused or unconfirmed batches).
5. Reference and database restored together are not detected across restarts.
6. V1 data remains unauthenticated (N7, N11, N16, N17).

State at handover: HEAD and local `origin/main` are the required baseline (no fetch); nothing
is staged, committed or pushed; the three showcase files and `.claude/settings.json` keep their
SHA-256 values and stay untracked. No access to `G:\vela`, the Windows `vela.db` or an
installed Android database; no device, emulator, broker, network or training activity.

`UX_UI_PUBLISHED=15/100`, `UX_UI_CANDIDATE=20/100`.

## Next

1. Independent host audit of this phase, in a new conversation.
2. Separately authorized Android runtime acceptance.
3. Only after both, plus a trusted time source, approved tolerances and an authenticated
   reference: a separately authorized real collection.

No 3.a.8, UX-05, live collection, broker activity, model training or REAL unlock is started.

## 3.a.7-R1 — Lifecycle, Connection Continuity and Capacity Safety

Remediation date: 2026-11-30. Same published baseline `cbcd4da492de856c654042f5188bbaafa7521f70`.
Implementation only: no stage, commit or push. **Not independently audited.** Evidence:
`C:\Android\audits\phase-3a7-r1-remediation-20261130`.

The independent host audit of 2026-11-30, in a separate conversation, ended
**BLOCKED_3A7_HOST_PUBLICATION** (blockers B8, B9, B10; non-blocking N19–N27). Its report,
`C:\Android\audits\phase-3a7-independent-audit-20261130\audit-report.md`, is unchanged and that
decision stands. This section describes the remediation; only another independent audit can
accept it.

Where the sections above describe stop, rotation, connection recording, the session limit of the
ledger or the card states differently, **this section describes the current sources**.

### Reproductions on the unchanged candidate

Before any change, the audited candidate was shown to be byte-identical to the audit's final
state, its reproductions were run in disposable copies, and 19 permanent regressions were written
and run against the unchanged production code: **19 of 19 failed by assertion**.

| Blocker | Reproduced behaviour of the candidate |
| --- | --- |
| B8 | Stop or interrupt during a rotation (same and other thread, 4 of 4): later input still `QUEUED`, the new session active. Interrupt during the old session's drain: the waiting delivery written. Stop or interrupt during a start: the start answered `Started` and input was `QUEUED` |
| B9 | Connection lost, then rotation: the new session read `NO_DATA`; after recovery `RECORDED_WITHOUT_PROBLEMS`, and the recovery was `REJECTED_INVALID_STATE` |
| B10 | With the verifier limit lowered to 20 in a disposable copy: 44 batches acknowledged, generation 46 committed, every read `UNVERIFIABLE_INTEGRITY` and the owner `INTEGRITY_VIOLATION` after reopen |
| N19 | The old session's batch failed during a rotation and the run continued in `id~1` |
| N20 | The card said "No hay una recolección en marcha." with stop disabled while input was `QUEUED` |
| N21 | `connectionLost` blocked the calling thread for 1718 ms; a failed record was dropped |

### Lifecycle contract (B8)

A **run** is one explicit collection, from `start` until its end is recorded or given up. Stop
and interrupt belong to the run, not to the session receiving input.

- **Linearization point:** the moment the request is written on the run, under the one lock that
  also routes input and moves a run to a new session. From it on: no delivery is accepted, no
  session is opened or announced, and after an interrupt nothing still queued is written.
- **In flight:** an operation whose admission was read before that point. It reaches its actual
  outcome; it is never reported as rolled back because of the request. The admission is read in
  `DurableDataset.commit`, immediately before the pending operation is recorded: a **withdrawn**
  session accepts no start (stop or interrupt) and no evidence (interrupt). Session ends and
  recovery are never withdrawn.
- **Never lost:** a request made while another consumer call runs answers `busy`, and that call
  carries it out before returning: the last check and the release of the claim are one step. No
  second call is needed, including during `start`.
- **Stop** writes what was accepted before it and records `STOPPED`. **Interrupt** discards what
  is queued and not announced, records every such delivery as discarded and records `FAILED`.
  An interrupt strengthens a stop; a stop never weakens an interrupt.
- **No false success:** `STOPPED` is reported only for a recorded end. An end that could not be
  recorded reads `RECONCILIATION_REQUIRED`, also on later calls, until recovery.

`DurableCollector.phase`: `IDLE`, `STARTING`, `ACTIVE`, `ROTATING`, `STOP_REQUESTED`,
`STOPPING`, `STOPPED`, `FAILED`, `RECONCILIATION_REQUIRED`.

| Request arrives | Outcome |
| --- | --- |
| Before the first session is announced | Start refused `TERMINATED_WHILE_STARTING`; nothing recorded; the identity stays unused |
| After it is announced | The session is recorded, ended at once, start refused `TERMINATED_WHILE_STARTING` |
| While a delivery is judged on arrival | The delivery is refused |
| During inspection or the clock question | Stop: the queue is written. Interrupt: nothing of it is written |
| During an announced write | It reaches its outcome; stop then writes the rest, interrupt discards it |
| While the old session writes before a move | Stop: written, no new session. Interrupt: discarded, no new session |
| Before the move is announced | The move is withdrawn; the old session is ended |
| After the move is announced | The new session exists, takes the request before it receives anything, and is ended |
| With an unknown outcome | The barrier stays; `RECONCILIATION_REQUIRED`; reconcile, resolve and recover as before |

A call that ends with a JVM error still marks the dataset for review; a request already made is
carried out by the next consumer call.

### Moving to a new session and failed sessions (N19)

The order changed. The old session first writes what it holds, **while still receiving input**.
Then **one operation** records its waiting connection changes and `ROTATED` end together with the
new session's `STARTED`, `ACTIVATED` and inherited loss. Input moves only after that commit is
confirmed; deliveries accepted meanwhile are handed to the new session, and what the old one
counted meanwhile is carried into the new one's record. At most one session is ever open.

| Outcome while moving | Effect |
| --- | --- |
| The old session failed or a request exists | No new session; the run ends |
| Database busy | Nothing recorded; the old session continues and a later call tries again |
| Withdrawn by a request | Nothing recorded; the old session is ended as asked |
| Other confirmed refusal (reference not written, storage rejected, sequence conflict) | The old session fails `STORAGE_FAILURE`; the run ends |
| Capacity | The old session fails `DATASET_CAPACITY`; the run ends |
| Unknown | The old session fails `PERSISTENCE_UNCONFIRMED`; reconciliation required |

A rejected input remains recoverable (the session degrades and continues); a failed session, an
unconfirmed record or a dataset that can no longer be written ends the run, also when nothing is
queued.

### Connection continuity (B9) and connection records (N21)

The run owns what is known about the connection: **unknown** (never reported), **lost** or
**connected** (recovered). A repeated loss, or a recovery with no reported loss, answers
`REJECTED_INVALID_STATE` and changes nothing. A new run knows nothing until told.

Three things are separate:

1. **It happened:** `APPLIED`, memory only, on the caller's thread. Nothing waits for storage.
2. **It is recorded:** a later consumer call writes the events in order; `connectionStatus()`
   reports how many still wait.
3. **It affects quality:** counted in the session's diagnostics and, independently, any
   `CONNECTION_LOST` event makes the session at least `PROBLEMS_RECORDED`.

- At most 64 changes wait per session. One that does not fit, or still waits when the session
  ends, is counted as `unrecordedConnectionChanges`.
- A change refused for a passing reason stays at the head and is tried again. One refused for
  capacity, or with an unknown outcome, ends the run; it is never counted as stored.
- A new session begins in the run's state: degraded, with its own `CONNECTION_LOST` event
  (detail `connection-v1;inherited`) and `inheritedInterruptions = 1`. It does **not** count an
  interruption: summed over sessions, `connectionInterruptions` equals the losses reported.
  A recovery is then accepted and recorded in it.
- A loss reported while the move is recorded is taken by both: counted once, recorded in the new
  session, which receives every delivery from then on. The old session's record holds none of
  that input.
- Losses reported while starting are part of the first session.
- After process death the recorded events remain; recovery leaves the session
  `REVIEW_REQUIRED`.

`durable-diagnostics-v2` adds `inherited` and `unrecordedchanges` and is written only when one of
them is not zero; every other record is byte-identical to v1. The V2 schema and its fingerprint
are unchanged.

### Capacity admission (B10)

One **ledger entry** is one committed operation of any kind: a session start (including a move),
an evidence batch, a session event (connection, checkpoint, end), a recovery or an import.
Reconciliation, review, acknowledgement and ownership change only the reference.

The writer never exceeds what the verifiers accept (`DurableCapacity`; production values are the
verifiers' own maxima; only tests lower them; no limit was raised):

| Bound | Value | Verifier |
| --- | ---: | --- |
| Ledger entries | 1,000,000 | Ledger audit: beyond it the whole dataset is unverifiable |
| Evidence rows (sessions, high water, receipts, revisions, lineage, flags) | 200,000 | Whole-dataset history reads |
| Sessions | 1,024 | Whole-dataset history reads |

The decision is made inside `commit`, before anything is announced, on the single owner's counts
(set by verification, advanced only by its own commits), and the write transaction confirms that
the ledger is still the one counted. A refusal is typed (`CommitRefusal.CAPACITY`), writes
nothing and leaves the dataset verified.

**Reserve for ending sessions.** After any operation one ledger entry must remain for every
session it leaves open:

```
operation that only ends sessions:  generation + 1                 <= limit
any other operation:                generation + 1 + openAfter     <= limit
```

At most one session is open at a time, so the reserve is exactly one entry. It covers an ordered
end, a failure record, an interruption and recovery after an unknown outcome: an operation that
turns out not to be applied consumes no entry, so each session needs at most one ending entry.
Reconciliation consumes none. Session events are not evidence rows and a start counts its own, so
rows and sessions need no reserve. A connection record or checkpoint can never use the reserve.

On refusal: evidence batches are refused whole with `DATASET_CAPACITY`; the session fails, its
end is recorded in the reserve, the batch answers `capacityExhausted`, a new start answers
`CAPACITY_EXHAUSTED`, and the card says storage reached its limit. The exhausted dataset stays
readable and reopens `READY`. Nothing is deleted and no retention exists.

**Consequence to weigh before any collection.** The history-read bounds are the binding ones: a
new bar takes about four rows, so a dataset holds roughly 50,000 bars, or about 200,000 quote or
trade receipts (about three and a half minutes at 32 symbols and 30 quotes per second). Before
R1 the writer went on and the whole-dataset history reads refused from that point. **Scalable
storage remains mandatory before real collection.**

Per-query selection bounds (receipts per snapshot, instruments per snapshot, receipts per minute,
page sizes) are not admission limits: a narrower query answers.

### UX-04 states (N20)

The card now also shows "Recolección activa: cambiando de tramo", "Detención solicitada" and
"Deteniendo la recolección". Stop is offered whenever the run is receiving input, whatever needs
review; while ending it reads "La detención ya fue solicitada." and never "stopped" before the
end is recorded. A failed or unrecorded end still reads "La recolección requiere revisión".
Capacity exhaustion is explained in words. The production card is unchanged: "Sin iniciar",
"No disponible", both buttons disabled. No UX-05.

### Disposition of N19–N27

| ID | Severity | Location | Finding | Disposition |
| --- | --- | --- | --- | --- |
| N19 | LOW | `DurableCollector`, rotation | A session failing during a rotation did not end the run | **Fixed:** atomic move after the old session finished writing; every failure ends the run |
| N20 | LOW | `CollectionReadiness`, card presentation | A running collection shown as not running | **Fixed:** stop follows the run's state; transitional states added |
| N21 | LOW | `DurableCollector`, connection | Durable write on the caller's thread; dropped on failure | **Fixed:** bounded ordered queue written by consumer calls; losses counted |
| N22 | INFO | `LedgerAudit`, `HistoryLimits` | Latency grows; history reads refuse beyond 200,000 rows while writing continued | **Partly resolved:** writing now stops at the history bounds. Latency growth and scalable verification **deferred** to the performance checkpoint |
| N23 | INFO | `ReviewReason`, `DurableDataset.adopt` | `OWNERSHIP_VIOLATION` and `INTEGRITY_VIOLATION` review reasons never recorded; `verify()` adopts a foreign next-revision reference | **Documented:** both reasons are reserved and never recorded; the state table above is corrected. Adoption of a foreign next revision is outside the threat model (the reference is changed only by the owner) and **deferred** with reference authentication |
| N24 | INFO | `DurableCollector.offer` | A JVM error during `offer` set no review requirement | **Fixed** when the run concludes: an aborted session requires review. Until the next consumer call nothing is written to say so, and process death leaves the session `REVIEW_REQUIRED` as before |
| N25 | INFO | `LedgerAudit` | V2 reader accepts a change of the metadata fixed key | **Retained:** no evidence in it; an owner refuses it |
| N26 | INFO | Reader opening | Generic failure while a hot journal remains | **Deferred** to the Android runtime check; safe (reproduced again: 24 of 33 kills that left a journal) |
| N27 | INFO | `ReferenceStore` | Directory force on Windows, non-canonical lock key, Android busy and savepoint behaviour | **Deferred:** runtime gates |

### Guards promoted from the audit's probes

`DurableGuardRegressionTest` now covers the five mutations only audit probes detected: A04
(receipt envelope digest), A09 (reader refuses a reference that went back), A20 (reconciliation
does not resume a session), A25 (review blocks writes), A39 (stored provider conflict). A11, A17
and A23 remain redundant by construction:

- A11: skipping a generation leaves its other rows outside the ledger, and every operation the
  application writes that adds a session also adds its receipts or events.
- A17: the announced receipts are already established by the ledger audit, which requires every
  row to match and an applied operation to be the last entry with its content digest.
- A23: a changed reference is still refused, because replacing it is a compare-and-swap.

### Contract changes against the audited candidate

| Item | Change |
| --- | --- |
| Stop or interrupt while a consumer call runs | Carried out by that call; before, it had to be asked again, and a rotation lost it |
| Stop during a start | The start is refused; before, it succeeded |
| `connectionLost`, `connectionRecovered` | Write nothing on the caller's thread; duplicates and unreported recoveries are rejected |
| Rotation | Old session writes first; one operation records both; before, the new session was recorded first |
| A move that cannot be recorded for a storage reason | Ends the run; before, the old session continued |
| A dataset that can no longer be written | The next processing call ends the run |
| History-read bounds | Enforced at writing |

Changed existing tests:

| Test | Change |
| --- | --- |
| DurableCollectorTest, clock callback | A stop asked during the start is now carried out by it (start refused, nothing stored, then started again); a stop asked during a write is carried out by that call, so a later offer finds nothing collecting |
| VelaCollectionReadinessTest | Three new states allowed and their wording asserted; 960 fact combinations instead of 600 |
| DurableFixtures | Optional capacity for owners and readers |

### Validation on the final R1 sources

Offline host only, JDK 17 with SQLite JDBC. **Nothing ran on Android.**

#### Tests on the final sources

| Run | Suites | Tests | Failures, errors, skipped |
| --- | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 191 | 3267 | 0 |
| Full Release, `--rerun-tasks`, after Debug | 191 | 3267 | 0 |

All 3125 case names of the audited candidate are present in both variants; 142 are added (the six
new classes below, and one new case each in DatasetQualityEvaluatorTest and
OfflineCollectorSessionTest, which enumerate the new reason and rejection). All 2967 published
names are present except the one renamed in 3.a.7.

Dataset and UX groups per variant, counted from the full runs: **1090, 0 failures** (history
170, collector 184, ingestion 197, domain 102, storage 81, durable 213, quality 63,
integrity 12, Android adapter contract 4, UX-01 4, UX-02 23, UX-03 24, UX-04 13).

| New R1 class | Cases | Covers |
| --- | ---: | --- |
| CollectorTerminationRegressionTest | 14 | The B8 and N19 reproductions (failed before the change) |
| CollectorConnectionRegressionTest | 5 | The B9, N20 and N21 reproductions (failed before the change) |
| CollectorLifecycleMatrixTest | 59 | Requests during the clock, inspection, admission, every commit point of a write and of a move, drain, escalation, repetition, concurrent start, unknown outcomes, obsolete callbacks, 120 randomized runs with exact accounting, card states |
| CollectorConnectionContinuityTest | 25 | Cycles across sessions, changes during every point of a move, duplicates, start, queue overflow, requests during recording, unconfirmed records, restart, diagnostics versions |
| CollectorCapacityTest | 32 | Limits one short, exact and one over; ledger, rows and sessions; requests, rotation, connection records, unknown outcomes and reopening at capacity; competing operation; imports and the writer alone |
| DurableGuardRegressionTest | 5 | A04, A09, A20, A25, A39 |

Randomized request runs on the final sources moved up to six sessions before the request landed;
every answered delivery was in exactly one durable count, none was accepted after a request
returned, and a stop wrote all it accepted.

#### Fault injection and process death (audit probes, run on the R1 sources)

| Probe | Result |
| --- | --- |
| Fault at each storage statement, transaction end and reference replacement, five kinds | 1360 runs, 65 distinct boundaries: no acknowledged loss, no false rollback, no duplicate, no integrity violation (fewer boundaries than the candidate's 1500 runs: a move now takes fewer commits) |
| Real process kills during collection (not power loss) | 80 kills, 575 acknowledged: none lost, no duplicate, no violation; reconciliation 16 committed and 37 not committed; second owner refused while alive (10 checks) |
| V2 alteration matrix, rollback, reconciliation, contention and other audit probes | Pass |
| Capacity probe with the verifier limit lowered to 20 | Before: generation 46, every read unverifiable. After: 18 acknowledged, generation 20, end recorded, reads complete, reopens `READY` |

Of the 72 cases of the audit's probe classes, 66 passed unchanged. Six failed for expected
reasons: the capacity probe needs the lowered copy (it passes there), and five rely on the old
order (their trigger fired on the old session's write or on a routed identity that no longer
precedes the drain, or they expected a connection change to write on the caller's thread).
Archived copies adapted only in how they reach the moment under test, with every safety
assertion kept, passed 9 of 9.

#### Mutations

Disposable checkouts of the final sources, one mutation at a time in each, original bytes
restored and compared. Detected means at least one assertion failure in a completed run; compile
errors, timeouts and memory failures do not count. The unchanged controls passed (135 and 286
tests).

| Set | Result |
| --- | --- |
| R1: 29 mutations, each removing one guarantee | **29 of 29 detected** |
| The audit's 44 mutations, against the repository's own tests | **41 detected**; A11, A17 and A23 survive as redundant. At the audit, five more (A04, A09, A20, A25, A39) were detected only by its probes |

| Guarantee | Mutations | Failing assertions |
| --- | --- | --- |
| Termination kept across a move or a busy call | R01 request not carried into the new session; R05 request made during a call forgotten | 12, 2 |
| Interrupt admission barrier | R02 no withdrawal read before announcing; R03 no evidence withdrawn | 12, 2 |
| Start cancellation | R04 session being recorded not withdrawn | 10 |
| Inherited connection state | R06 not inherited; R07 not among the new session's events | 13, 3 |
| Reconnection accounting | R08 inherited loss counted again; R09 unreported recovery accepted | 13, 1 |
| Connection record failures visible | R10 overflow uncounted; R11 waiting changes uncounted; R12 refused change dropped; R22 loss not affecting quality | 1, 1, 1, 1 |
| Failed-session barrier | R13 failed session continued; R14 storage failure of a move treated as passing | 1, 1 |
| Capacity admission | R15 no check before an operation | 20 |
| Capacity counted consistently | R16 evidence rows not counted; R17 sessions not counted | 2, 2 |
| Reserve for ending | R18 no entry kept per open session | 15 |
| Truthful state | R19 stop offered by card phase only; R20 ending shown as stopped; R21 unrecorded end reads as ended; R28 exhaustion not shown | 2, 1, 5, 5 |
| Accounting and fail-closed ends | R23 closed session still answers; R24 counts during a move dropped; R25 input during a move dropped; R26 aborted delivery needs no review; R27 unwritable dataset keeps the run; R29 unrecorded end not released | 3, 8, 8, 1, 2, 1 |

#### Static and build checks

| Check | Result |
| --- | --- |
| Safety scan (working tree, clean candidate, published baseline) | `allowed_phase2v_submit=11 suspicious=0 forbidden=0` in each |
| lintDebug and lintRelease, candidate against baseline | Each: 1 error (`NewApi`, `core/Symbols.kt:40`), 14 warnings, 1 information; 0 added, 0 removed; no new suppression. **Global lint is not green** |
| `git diff --check`; whitespace and final newline of all 80 phase files | Clean |
| APKs from a clean checkout through `phase-3a7-runtime.init.gradle` | Debug, release (unsigned) and test APK assembled; app manifests identical to the published baseline; added classes only under the dataset packages and `ui/dashboard`; credentials empty and manual Paper submit false; one instrumentation, `Phase3a7Runner`. **Nothing installed or run** |
| Contracts | V1 and V2 schema fingerprints unchanged; Room v9; no build, dependency, manifest or migration change |

APK SHA-256 (test only, rebuild and recheck before any execution): debug
`48437C98DDDE3F802675A4C4B562EDD223C42E872F1B5EEA7EC2798EF86AE8A4`, release unsigned
`D3627D86FFCBFF5508E1410BDE5C60FBB3A606B47ECD8203EEE38FDA5E45494D`, test
`3B3E6D1ABED88201CBF83FD0A2B96731B4C7E014014AFBDE776CA24A51A57406`.

#### Performance (host; targets not met)

Same probe, audited candidate against R1, alternated on one machine. Not device results.

| Measure | Candidate | R1 |
| --- | --- | --- |
| 500-row quote batch call, p95 (2 runs) | 180 and 151 ms | 156 and 157 ms |
| 500-row bar batch call, p95 (2 runs) | 396 and 395 ms | 409 and 414 ms |
| 500-row bar batch call, p50 (2 runs) | 368 and 372 ms | 384 and 364 ms |
| Authenticated session listing, 22000 quote rows | 2045 and 1846 ms | 1798 and 1796 ms |
| 32 symbols at 30 quotes/s: the 32 calls (4 runs) that moved to a new session | all over 100 ms, 108 to 134 ms | 29 under 100 ms, at most 106 ms |
| Same, 6 runs of 65 s with default bounds: runs with refused deliveries (all counted) | 1 of 6 (211 of 62398) | 2 of 6 (275 and 279 of 62398) |

The refusals follow isolated pauses of about 0.5 s; in the runs that recorded them those calls
did not move to a new session, and pauses of that size appeared in both versions. No difference
beyond run-to-run variation was found except the shorter move. The 100 ms batch target, growing
verification cost and read/write contention remain.

#### Found and corrected during R1 validation

| Found | Action |
| --- | --- |
| A withdrawal answer as a new writer rejection broke the rule that every rejection has a reason of the same name | The writer answers "not attempted", which already means nothing was stored |
| Mutation R01 (a request not carried into the new session) survived: only a microsecond window distinguishes it | A test point, like the commit protocol's, offers a delivery as soon as a session receives input; R01 is detected |
| Three new tests were wrong (a reader left open, quality flags missing from a row count, requests too early to meet a move) | Tests corrected; production unchanged |

### Remaining limitations

- Nothing ran on Android; no trusted time source, approved tolerance or reference authenticator.
- Android SQL behaviour, the Android writer lock, device rendering and validation against real
  market data are not established.
- Combined rollback of reference and database is undetectable across restarts; V1 N7, N11,
  N16 and N17 are unchanged.
- Verification still grows with the dataset; reads and writes still contend; the 100 ms batch
  target is not met on the host; a dataset holds only minutes of full-rate quotes.
- The connection state is not carried from one run to the next.
- R1 added three prepared Android cases (stop and interrupt during a move, connection across a
  move, capacity), compiled only. A process kill on Android is still not part of the plan.

### Files of R1

The phase now has 80 paths: 28 modified and 52 new against the published baseline. R1 changed 24
of them against the audited candidate and added no production file.

| Kind | Files (under `android/app/src/`) |
| --- | --- |
| Production (12) | `main/.../core/marketdataset/`: `collector/{CollectorModels, OfflineCollectorSession}`, `durable/{DurableCollector, DurableDataset, DurableEvidenceWriter, DurableModels, LedgerAudit, SessionJournal}`, `ingestion/ValidatedEvidenceWriter`, `quality/DatasetQualityReport`, `readiness/CollectionReadiness`; `main/.../ui/dashboard/VelaCollectionReadinessPresentation` |
| New unit tests (6) | `test/.../core/marketdataset/durable/`: `{CollectorCapacityTest, CollectorConnectionContinuityTest, CollectorConnectionRegressionTest, CollectorLifecycleMatrixTest, CollectorTerminationRegressionTest, DurableGuardRegressionTest}` |
| Modified unit tests (3) | `test/...`: `core/marketdataset/durable/{DurableCollectorTest, DurableFixtures}`, `ui/dashboard/VelaCollectionReadinessTest` |
| Modified Android tests (2, compiled only) | `androidTest/.../runtime/phase3a7/{Phase3a7DurableRuntimeTest, Phase3a7Harness}` |
| Documentation (1) | `docs/phase-3a7-collector-runtime-readiness.md` |

### R1 verdict

**PASS_3A7_R1_REMEDIATION_IMPLEMENTED_HOST**

B8, B9 and B10 and the three LOW findings are fixed on the host, with permanent regressions,
and the validation above passes. This is the implementer's validation, **not an independent
audit and not publication approval**. The audit's `BLOCKED_3A7_HOST_PUBLICATION` stands until
another audit, in a genuinely new conversation, decides otherwise.

`ANDROID_RUNTIME_NOT_ACCEPTED` · `LIVE_COLLECTION_NOT_AUTHORIZED` · `PERFORMANCE_TARGETS_NOT_MET`

State at handover: HEAD and local `origin/main` are the required baseline (no fetch); nothing is
staged, committed or pushed; the three showcase files and `.claude/settings.json` keep their
SHA-256 values and stay untracked. No access to `G:\vela`, the Windows `vela.db` or an installed
Android database; no device, emulator, instrumentation run, installation, broker, network or
training activity.

`UX_UI_PUBLISHED=15/100`, `UX_UI_CANDIDATE=20/100`.

Next: an independent host audit of the whole phase including R1, in a new conversation;
publication only if its gates pass. No 3.a.8, UX-05, live collection or Android execution is
started.

## Final independent host audit — 3.a.7 + R1 + UX-04 (2026-11-30)

**READY_3A7_R1_HOST_FOUNDATION_TO_PUBLISH.** Independent AI review in a new Codex conversation
that did not implement this phase, UX-04 or R1; not human certification. The prompt named Claude
Sonnet 5.5; this audit was performed by Codex, disclosed before work. Evidence and full report:
`C:\Android\audits\phase-3a7-final-host-audit-20261130\audit-report.md`.

This section supersedes earlier implementation-only/not-audited status statements for the
current candidate. All previous **BLOCKED** decisions and the original independent report are
preserved as history. No production or repository test source was corrected by this audit.
The only repository edit by the auditor is this final audit record and its note at the top.

### Inventory, independence and correctness gates

Entry HEAD, local `origin/main` and independently queried remote main were all
`cbcd4da492de856c654042f5188bbaafa7521f70`. Exactly 80 phase files (28 modified, 52 new), four
excluded protected files, empty staging. All hashes matched R1 handover. R1 changed 18 paths
and added six; the other 56 retained the original audit's hashes. Clean current/pre-R1 copies,
actual disposable SQLite rows, external references and fresh test reports were inspected.
The three VelaShowcase files and `.claude/settings.json` remain intact and excluded.

| Gate | Independent result |
| --- | --- |
| B8 | Old ignored stop/interrupt during start and rotation, and the queued drain write, reproduced. Current requests survive busy calls and transitions; no false stopped state or unauthorized post-interruption evidence write demonstrated |
| N19 | Old failed segment continuation reproduced. Current old drain precedes one atomic old-end/new-start operation; failed or unknown outcomes cannot activate a healthy continuation |
| B9 | Old rotation erased loss and rejected recovery. Current inherited state, later recovery, per-segment problematic quality and one-loss accounting verified |
| N21 | Notification caller does memory work only (fresh blocked-storage case: 0 ms). Bounded ordered queue of 64 changes; only durable acknowledgement removes a head; refused/overflow/unwritten changes remain accounted |
| B10 | At a reduced ledger limit of 20, old sources acknowledged 44 and committed generation 46, then became unreadable. Current sources acknowledge 18, record the end at generation 20, read completely and reopen READY |

Start installs the logical Run under the routing lock. Delivery admission is queue insertion
after unlocked arrival judgment, under route/session locks. Termination monotonically records
the Run request, stops admission and publishes relevant withdrawals before releasing route.
Write admission is the dataset's final withdrawal read immediately before pending-reference
replacement. The complete critical section and admission boundary, rather than an isolated
field assignment, define the guarantee across threads. An operation already admitted may reach
its real outcome; cancellation is never proof of rollback. Rotation routes only after confirmed
atomic commit and carries the request before receiving input. Graceful stop drains only prior
admission and records STOPPED; interrupt discards queued/unadmitted evidence and records FAILED;
restart recovery records INTERRUPTED. An unrecorded end remains reconciliation/recovery required.

Eight same/cross-thread characterizations covered an offer awaiting its clock across termination:
without restart it returns null and stores nothing; after a later explicit start it can linearize
at new-run admission, storing exactly one correctly accounted new-session receipt. This generic
API promises no implicit transport-callback run token; no request was silently cancelled.
Future transport integration must define callback scoping explicitly.

### Capacity and reserve proof

Production bounds remain 1,000,000 ledger entries, 200,000 verified evidence rows and 1,024
registered sessions. An entry is a committed operation, not a receipt. Verified rows count two
per new session (registration/high water), every receipt/revision, all lineage and quality flags.
Session events consume neither evidence-row nor session capacity. Limits were not increased;
only test copies/configuration lower them. Refusal is whole-operation, before pending publication,
with transaction fencing of the counted state. No automatic retention or deletion.

Ordinary operations require `g + 1 + openAfter <= limit`; terminal-only operations use the
reserved entry with `g + 1 <= limit`. A supported run has at most one open segment even through
atomic rotation. Ends/recovery add only events, so no row/session reserve is needed. Resolve,
reconcile, review and ownership acquisition change only the reference. An unknown ordinary
operation is absent or applied with closing headroom retained; an unknown terminal is either
still open with its entry unused or already ended. Connection/checkpoint operations cannot spend
that reserve. Failed/unknown rotation leaves one session to end/recover, never two healthy opens.

This was verified beyond normal stop: 24 new combined -1/exact/+1 boundary and seven-point
rotation/termination/connection probes; permanent 32-case controls for all APIs and complete row
effects; 15 directed actual JVM kills at combined limits for append, rotation, termination,
connection and capacity refusal. Removing the reserve produced 15 completed assertion failures.
An exhausted dataset stays readable. Receipt-count estimates (roughly 50,000 ordinary bars or
200,000 quotes before overhead) are not guarantees. These owner-accepted protections remain
temporary offline bounds; scalable storage is mandatory before continuous real collection.

### Fresh host validation and mutation evidence

| Run | Suites | Cases | Failures / errors / skipped |
| --- | ---: | ---: | --- |
| Full Debug, forced rerun | 191 | 3267 | 0 / 0 / 0 |
| Full Release, forced rerun after Debug | 191 | 3267 | 0 / 0 / 0 |
| Targeted selection from each full variant | — | 1090 | 0 / 0 / 0 |
| New combined capacity probes | 1 | 24 | 0 / 0 / 0, audit-only |
| Lifecycle control + characterization | 2 | 22 | 0 / 0 / 0 (14 repository + 8 audit-only) |
| Connection/UX controls | 7 | 50 | 0 / 0 / 0 (43 repository + 7 audit-only) |
| Selected earlier/adapted preservation probes | 6 | 29 | 0 / 0 / 0, audit-only |
| Fault sweep / actual process kills | 3 | 17 | 0 / 0 / 0, audit-only |
| Comparable performance, each version | 1 | 4 | 0 / 0 / 0, audit-only |

All 3125 prior candidate names remain in each variant, with 142 added. All applicable published
2967 cases remain; one intentional N15 rename replaces waiting with answering without waiting,
retaining/strengthening single-write, barrier, unknown-quality and balanced-accounting assertions.
Targeted groups: history 170, collector 184, ingestion 197, domain 102, storage 81, durable 213,
quality 63, integrity 12, Android contract 4, UX-01 4, UX-02 23, UX-03 24, UX-04 13.

The first full Debug attempt hit the external 12-minute task bound and is not a passed run
(incomplete: 56 suites/861 cases, one framework failure, one interrupted skip). The complete
20-minute-bounded rerun passed with no product/test edit. The full-class R15 mutant also timed
out and counts as no detection; an existing permanent admission test then completed and detected
it by assertion against its fresh passed 32-case control. Setup/compile/time/memory failures
never count as mutation detections.

Seventeen essential R1 mutations freshly detected, 79 completed assertion failures:
R01/R02/R05/R13; R06/R07/R08/R09/R10/R12/R19/R20/R22; R15/R16/R17/R18. All mutated sources
restored byte-exact in disposable copies. The historical 29/29 R1 and 44-mutation reports were
reviewed, not falsely claimed as entirely rerun. The five earlier probe-only gaps now have
meaningful permanent assertions in DurableGuardRegressionTest, all passing fresh.

Two additional non-blocking observations qualify earlier claims:

- **N28, LOW:** A11 is not universally redundant. For a sole empty start generation, deletion of
  the session/high-water/events while preserving ledger/reference is refused by the current
  guard (fresh control passes) and accepted by its skip-generation mutant (fresh audit assertion
  fails). The current defense is retained; permanent repository coverage is missing. No product
  fix was made. A17/A23 remain redundant with complete reconciliation and reference CAS under
  the supported contract. Artificial 100% mutation coverage is not required.
- **N29, INFO:** Early queue overflow counts unrecorded changes but the interruption counter can
  count only retained losses: 40 loss/recovery cycles produced 64 durable changes, 32 counted
  interruptions and 16 explicitly unrecorded changes, quality PROBLEMS_RECORDED. Thus R1's
  unconditional sum-equals-all-reported-losses sentence needs this qualification. No silent
  event loss or false healthy quality; do not interpret that counter as an exact total when
  changes are unrecorded. Overflow during rotation separately preserved all 41 loss counts,
  16 unrecorded changes and problematic quality in both segments.

Fresh recovery evidence: 1360 injected executions over 65 boundaries/five fault kinds; 80 actual
random JVM kills with 455 acknowledged receipts preserved, plus 15 directed kills at combined
limits. No acknowledged loss, duplicate, false rollback or pending-state bypass. Reconciliation
of the random kills confirmed 18 committed and 40 not committed. Live child owners refused a
second owner in 25 checks. Process kills do not establish physical power-loss durability.
The 29-probe selection also preserved 47 snapshots/208 checks, seven inconsistent pending states
plus intact control, references, schema and append-only guards. Original reproductions and the
nine adapted ordering probes retain their safety assertions; historical probe totals stay
separate from repository tests.

### Integrity, remaining findings and safety

V1 remains 7 tables / 7 indexes / 16 triggers, fingerprint
`a539bc2a020922419c27ae782d8c4bd43f02af4c642b1930dd8c59bc0bea6e47`.
V2 remains 9 / 11 / 21, fingerprint
`7f5b4907adb87408695a8ec9e206e4f7b377e552b3acf5458cf4a83284b87c99`.
Room v9 unchanged. Strict decoding, provider conflicts, historical completeness, snapshot/replay,
B1 and N12 preserved. Quality policy V5; durable diagnostics v1/v2 remain supported. No migration,
installed-data access or operational import.

V2 protects full envelopes, receipt clocks, membership/source, operation chain, deletion and
truncation against its trusted external reference. That reference is FILE_PERMISSIONS_ONLY,
not production authenticated. Combined genuine database/reference rollback remains undetectable
for a new instance; later-state holders detect it. V1 N7/N11/N16/N17 remain unauthenticated;
new V2 digests never authenticate old V1 evidence. Missing/damaged/foreign references are not
rebuilt from database evidence.

| ID | Final disposition and remaining gate |
| --- | --- |
| N19/N20/N21 | Corrected host behavior, with N29 counter qualification. UX rendering remains a device gate |
| N22 | Capacity protected; growing verification latency/memory, bounded active storage and read/write concurrency remain mandatory before continuous collection |
| N23 | Reserved review reasons documented. Foreign next-reference adoption remains outside owner-only reference trust; authentication plus freshness/combined-rollback protection pending |
| N24 | Review recorded on conclusion; until then an open session/process-death recovery cannot read as healthy completion |
| N25 | Fixed metadata key discrepancy retained; no evidence in that key, owner refuses, evidence authentication unchanged |
| N26 | Safe generic failure over hot journal until writer opens; fresh 22 of 34 journal-present random kills. Android behavior must be validated |
| N27 | Windows directory force unsupported/ignored, no power-loss guarantee; canonical lock identity and Android busy/savepoint/rename behavior remain runtime gates |

Fresh safety on workspace, candidate and baseline: `allowed_phase2v_submit=11 suspicious=0
forbidden=0`. Fresh lintDebug/lintRelease on both trees: 1 error (NewApi, Symbols.kt:40), 14
warnings, 1 information, zero added/removed findings. **Global lint is NOT green.** No new
suppressions/disabled/ignored tests. All 80 files pass whitespace/newline checks; git diff --check
clean. Protected hashes unchanged.

Debug, unsigned Release and AndroidTest APKs freshly compiled; all **19** prepared Android tests
compiled, **not executed**. App manifests match the published baseline. Every dedicated safe
BuildConfig has empty credentials and `MANUAL_PAPER_SUBMIT_COMPILED=false`. Read Only remains
non-executing, Auto Paper off, REAL locked; no collector startup, new broker path or background
collection. Android read adapter/factories/runner/assertions inspected, not runtime accepted.

### Performance, UX-04 and next checkpoint

Same four-case workload, sequentially with no other audit build. The module enforces Xmx384m /
SerialGC (actual max heap 371 MB in both; the init's 512m request is overridden). One before/after
pair is not statistical equivalence or a claim that rare refusals disappeared.

| Fresh measure | Pre-R1 | R1 |
| --- | ---: | ---: |
| 500-row quote p95 / batch throughput | 188.248 ms / 3366 rows/s | 163.836 ms / 3463 rows/s |
| 500-row bar p95 / batch throughput | 437.112 ms / 1278 rows/s | 416.892 ms / 1299 rows/s |
| Paced 32×30/s offered / committed / stored | 62399 / 62399 / 62399 | same |
| Paced refused / unaccounted | 0 / 0 | 0 / 0 |
| Peak queued+in-flight backlog, queue bound 256 | 172 | 127 |
| Peak heap / max | 106 / 371 MB | 109 / 371 MB |
| Rotation-bearing call p50 / p95 / max, 8 samples | 123.942 / 132.175 / 146.673 ms | 95.076 / 98.034 / 100.034 ms |
| Paced database bytes | 51695616 | 51687424 |
| Database bytes/receipt: quotes / bars | 770 / 2116 | same |
| Authenticated listing: 22000 quotes / 9000 bars | about 1.9 s / 7.3 s | about 1.9 s / 7.3 s |

The 100 ms batch target remains unmet. Read/write contention still causes counted refusals or
unknown persistence and stops, not silent loss. The historical 1 of 6 versus 2 of 6 runs with
half-second pauses is insufficient evidence of equal latency/refusal frequency; this zero-refusal
pair does not erase it. No integrity check was removed and no device/day performance is claimed.

UX-04 accepted at host source level: truthful inactive/starting/active/rotating/requested/stopping/
stopped/failed/reconciliation states, unknown “No disponible”, production disconnected with start
and stop disabled; UX-01–UX-03 preserved. **No device-rendering acceptance.** Successful controlled
publication of these audited files moves published UX/UI from 15/100 to **20/100**. No extra UX
milestone is added by this audit or remediation.

`ANDROID_RUNTIME_NOT_ACCEPTED` · `LIVE_COLLECTION_NOT_AUTHORIZED` · `PERFORMANCE_TARGETS_NOT_MET`

`PRODUCTION_TRUST_REFERENCE_PENDING` · `PRODUCTION_CLOCK_POLICY_PENDING`

After publication, the next operational readiness checkpoint is **plan only**: scalable incremental
verification, bounded writable storage, safe concurrency, measured throughput/memory/storage,
authenticated reference with combined-rollback freshness, trusted clock plus approved admission
tolerances, Android SQL/filesystem/process-death/multi-process validation and UX-04 device rendering.
Preserve 95% technical roadmap / 5% concrete UX improvement. Preserve future Settings
“Vinculación con Alpaca”: secure credentials, status, explicit verification and Paper/Real.
Real-time candlestick visualization is a proposed future UX improvement, not live-data permission.
No checkpoint implementation, 3.a.8, UX-05, Android execution, installation, live collection,
broker activity, model training or REAL unlock was started. No G:\vela, Windows vela.db or
installed Android database was accessed.

Publication representation: standard Git normalization changes CRLF to LF in three new R1 test
files (CollectorCapacityTest, CollectorConnectionContinuityTest, CollectorLifecycleMatrixTest).
Their working files remain byte-identical to the audited candidate; all nine affected compiled
class files are byte-for-byte identical before and after normalization. Every staged blob was
checked against the canonical candidate representation; no production or test logic changed.
