# Phase 3.a.4 — Offline raw ingestion and deterministic canonicalization

Implementation date: 2026-11-14 (America/Buenos_Aires).
Required HEAD and local origin/main: `3198ac4dee56fd8a89451bb5577b7b33e43e1bb6`.
Implementation only: no stage, commit, push, pull, merge, rebase or reset.
Original implementation verdict: **PASS_3A4_RAW_INGESTION_CANONICALIZATION_IMPLEMENTED**.

The independent audit subsequently recorded **BLOCKED_3A4_PUBLICATION** (H1/M1/L1).
That historical result and its original evidence are preserved. The original
implementation inventory/results below are not a publication approval. See the
3.a.4-R1 remediation section at the end for the scoped correction and new results.

## Architecture and reviewed boundaries

Reviewed the published 3.a.1 architecture, 3.a.2 domain, 3.a.3 store/schema and R1
evidence closure, plus the actual operational parser/stock and test clients,
AppState, dashboard Home and navigation. The operational JSON parser uses numeric
conversion and millisecond consumers; it is not reused as dataset truth. Those
clients/parser and their wiring are unchanged.

New isolated package: `core.marketdataset.ingestion`.

| File | Responsibility |
| --- | --- |
| DatasetIngestionModels.kt | Explicit source/version/receipt inputs, bounded limits, safe diagnostic/control/result types |
| LosslessDatasetJson.kt | Bounded strict JSON grammar with original numeric-token slices |
| AlpacaDatasetParser.kt | Offline q/t/b/u adapter; typed provenance and injected clocks/positions |
| MinuteBarCanonicalizer.kt | Pure complete-prefix replay of provider minute bars and explicit updates |
| OfflineDatasetBatchIngestor.kt | Explicit synchronous append through an already-open MarketDatasetStore |

No production consumer instantiates this package. It is not connected to the
application, operational streams, pipeline coordinator, Paper, risk, broker,
legacy Room, ML or any background service. A caller must explicitly supply an
already-open separate store and retain responsibility for closing it. Merely
loading these classes performs no IO. No installed Android DB or Windows vela.db
is opened. Operational Room stays v9; physical market schema V1 is byte-unchanged.

The domain isolation test is narrowly extended to allow this dedicated ingestion
package. Its seven-file pure-domain dependency checks remain; new isolation tests
reject external ingestion consumers, operational/Android/network/IO imports,
hidden clocks, binary floating-point authority and asynchronous writers.

## Provider audit and exact V1 field policy

Checked the official [Alpaca stock-stream schema](https://docs.alpaca.markets/us/docs/real-time-stock-pricing-data):
q is quote, t trade, b minute bar and u updated bar. Bar t is the minute start;
late trades can cause updated bars. The documented quote/trade formats also carry
exchange, conditions and tape, which V1 cannot persist. Quote sizes retain their
provider units (round lots), without conversion. No live sample or endpoint was
accessed; timing, completeness and real-feed quality are not validated here.

| Type | Accepted fields | V1 boundary |
| --- | --- | --- |
| q | T, S, t, bp, ap; optional bs/as | Prices exact and positive; sizes nonnegative integer tokens; no exchange/conditions/tape columns |
| t | T, S, t, p, s; optional i | Exact positive price, nonnegative integer size; supplied native ID must be nonnegative Long |
| b/u | T, S, t, o, h, l, c; optional v/n/vw | Exact OHLC, nullable volume/count/VWAP; volume integer token, count nonnegative Long |
| success | connected/authenticated/other status | Safe control classification only, no provider message retained |
| subscription/error | Classification and safe fingerprint | No raw price envelope, payload logging or provider error text |
| Other event tags | Stable UNKNOWN_EVENT_TYPE quarantine | No daily bars, trade corrections/cancels, status-price or future-type fallback |

Any unrecognized field on a market object, including bx/ax/x/conditions/tape or an
unknown field, quarantines that object as MATERIAL_FIELDS_UNSUPPORTED_V1. This is
deliberately conservative: ordinary full provider q/t objects containing those
fields cannot yet be ingested as lossless V1 evidence. Only the documented supported
subset is accepted; complete raw-provider fidelity is NOT claimed. Even an empty
conditions array is not silently discarded. Future complete payload support needs
an explicitly designed schema V2/migration and a new parser contract.

Missing optional fields stay null. Explicit JSON null is not absence and is rejected
for numeric fields. Symbols are preserved exactly without implicit trim, uppercase,
URL decoding, asset guessing or provider-feed inference. Timestamp lexemes/offset
spelling and full JSON whitespace/field ordering are not durable V1 fields: the
stored authority is UTC seconds+nanos and supported typed payload values/lexemes.

## Precision, timestamps, provenance and versions

JSON numeric tokens never become Number, Double or Float. The lexer checks JSON's
leading-zero, fraction and exponent grammar, rejects duplicate decoded keys,
unpaired surrogate strings, trailing input and malformed/non-finite tokens.
Original accepted decimal spellings enter RawMarketDecimal unchanged. Canonical
values use its existing ExactMarketDecimal, so 1.0 and 1.00 agree numerically but
remain different raw evidence; adjacent 18-digit fractional prices remain distinct.

The published raw-domain grammar does not represent exponents. Valid JSON exponent
tokens in decimal payload fields are therefore explicitly quarantined as EXPONENT_UNREPRESENTABLE_V1, not
expanded, rounded, normalized under the same parser version or falsely called
malformed JSON. Integer IDs/counts separately require integer spelling. The domain
and raw fingerprint semantics are not modified.

RFC3339 parsing uses a strict explicit-offset form and OffsetDateTime, preserving
0–9 fractional digits as UTC seconds+nanos. UTC offsets, negative epochs and date
boundaries are tested. Missing offset, unknown -00:00 offset, invalid date/time,
leap seconds and >9 fractional digits are rejected. No authoritative milliseconds,
Instant.now, system clock or timezone-default fallback exists. receivedAt and
availableAt are independently supplied per receipt, with availableAt >= receivedAt;
event time is not clamped to receipt time.

Caller configuration, not frame content/symbol, supplies provenance. Supported
configurations are ALPACA/IEX/REAL_PROVIDER + EQUITY; ALPACA/TEST/SYNTHETIC + SYNTHETIC;
and ALPACA/UNKNOWN/UNKNOWN + UNKNOWN. Other combinations fail closed. TEST and
UNKNOWN never become source candidates. IEX candidacy is only a provenance
prerequisite under the existing domain, never permission to train or trade.

ParserVersion=1, CanonicalizationVersion=1 and DatasetSchemaVersion=1 are pinned
for these first adapter semantics. Unsupported versions are explicit rejections;
future incompatible parser/canonicalization changes must increment their versions.
Physical SQLite user_version remains 1. No automatic migration occurs.

RawMarketEventEnvelope and its existing event/content/receipt identity constructors
are used unchanged. Source, instrument, event/receipt/availability clocks,
session/sequence, native ID, raw decimal lexemes and versioned references survive
through the existing store codec. Same symbol/time on different feeds stays separate.

## Canonicalization and causal history

This phase canonicalizes supplied provider b/u minute bars, **not q/t tick aggregation**.
There is no invented volume, trade count or calculated VWAP. Intervals are exactly
epoch-aligned [start,start+60); nonaligned bar timestamps are rejected, not rebucketed.
Original bars are PROVISIONAL with UNKNOWN quality: receipt of b is not a new claim
of provider finality or training readiness. Updates become REVISED with LATE/UNKNOWN.

The pure canonicalizer receives a bounded complete evidence prefix and explicit
logical cutoff. Evidence beyond availableAt=cutoff is deferred before conflict and
revision selection, preventing future information from changing an earlier cut.
Visible evidence is sorted by availability, receipt time, session/sequence and
content fingerprint; groups are sorted by logical identity. Transport list order
has no authority. The receipt clock/order is explicit input, not a provider sequence.

For each logical minute, b establishes revision 0. A later non-equivalent u creates
the next revision referring to the previous canonical content fingerprint, retaining
its own clocks and exact raw lineage. A 10:01 original remains available at 10:03;
its 10:05 correction is excluded until 10:05. No prior revision is rewritten.
Orphan updates, regressions in receipt/availability, different contents with the
same availability and distinct contradictory b values are quarantined rather
than silently choosing a latest value. Same native provider identity with different
content and same receipt position with different envelopes are also contradictions.

Numerically equivalent consecutive provider bar content produces no additional
canonical revision or doubled volume; the deterministic earliest representative
retains its lineage. Every raw receipt of an accepted batch at a different ingest
position goes to storage (see verification finding V2 for rejected duplicates).
Identical-position replay is acknowledged by the store's retry counts,
not relabeled a new provider event. Revisions can return to older values after an
intervening change; deduplication is not global by symbol/time/price.

This is a complete-prefix replay contract, not an arbitrary incremental merge.
Across batches the caller supplies the already-persisted relevant history. Before
R1, only the existence of supplied receipts was checked; the claim that omissions
could not bypass store guards was disproven by the independent audit. R1 adds an
atomic persisted-coverage check, described below. Late older evidence must not
retroactively rewrite immutable history. A future collector still needs a bounded
durable history-query/checkpoint policy; this phase does not invent a collector.

## Quarantine, bounds and persistence

Diagnostics carry a stable reason, safe fingerprint, ordinal and/or receipt
reference, parser version and configured source. No full payload, secret or
incidental exception message is exposed. Parser diagnostics hash bounded wire text;
oversized-input diagnostics use the first 16384 UTF-16 code units plus total length,
not a claimed full-frame digest. Code units are explicitly hex-framed before hashing,
so malformed surrogates do not collapse through UTF-8 replacement. Canonical diagnostics use the raw content
fingerprint and receipt reference. Control messages are classification-only.

**Quarantine is in-memory only.** V1 has no durable quarantine/complete-frame table.
No rejected input is reported as persisted, repaired or eligible for learning.
The caller must explicitly retain diagnostics/rejected input through a separately
authorized future quarantine design. Fingerprints are diagnostic content keys,
not anonymization or authenticity guarantees.

Hard limits: 16384 characters/frame; 128 top-level events/frame; JSON depth <=8 (root=0),
1024 nodes, 4096 decoded characters/string and 512 numeric-token characters.
The batch accepts at most 128 frames, 128 new contexts, 65536 total frame characters
and 512 combined prior/new evidence items. No unbounded queue or async buffer exists.
Excess is returned as LIMIT_EXCEEDED with no append; inputs are not silently dropped.

One explicit context is required per array element, including controls. Object
fixtures and wire arrays are supported. Controls are returned for inspection, but
a control mixed into the persistence boundary causes NON_MARKET_BATCH: it cannot
silently consume an ingest sequence or create a price identity. Any parse/canonical
quarantine rejects the entire append attempt. The caller must resolve/refile it;
the boundary does not skip a bad item then advance the contiguous high-water.

Accepted receipts are sorted by explicit session/sequence for the existing append
API. Session registration, raw inserts, canonical revisions, lineage and high-water
share the existing atomic transaction. Storage errors are returned as stable typed
codes and STORAGE_REJECTED, without automatic retries, exception swallowing or
success acknowledgement. Parsed/candidate outputs are not proof of commitment:
only appendResult != null means committed.

## UX-01 — first cumulative milestone

Added one compact **Estado de VELA** Card at the top of existing Home content,
using the established Compose Card, typography, spacing and scrollable column.
No navigation redesign, removed controls or change to existing screen callbacks.
The card has no callbacks, effects, state collection, database reads or dataset
construction. Advanced information remains on the existing Más → Diagnóstico screen.

Exact beginner-facing explanations:

- “Este resumen es de solo lectura: no envía órdenes ni inicia operaciones.”
- “Los datos para el aprendizaje todavía no se recopilan automáticamente.”
- “Próximo paso seguro: consultá Mercado para ver sus controles. Abrir esa pantalla no inicia la recopilación para el aprendizaje.”

The card deliberately states its own read-only capability, **not current mode**:
AppState is synchronous, so no stale mode snapshot is passed off as reactive state.
It makes no claim of active collection, dataset/model readiness, learning progress,
profitability or trading authority. Existing safety guards and REAL mode are untouched.

Host tests check exact Spanish truthfulness, no effects/actions/imports, one Home
insertion and unchanged routes, vertical wrapping without fixed width/height or
truncated maxLines, and an accessibility heading. These are source/state contract
checks using the existing test infrastructure, not a rendered Compose layout,
screen-reader session or device UX validation. No screenshot is fabricated.

Cumulative milestone: **5/100 — UX-01 implementation checks passed**, a roadmap
milestone, not a usability measurement or device acceptance claim. All four focused
contracts pass separately in Debug and Release, and both variants compile/pass
their full host suites. Real narrow-screen rendering and screen-reader verification
remain deferred because emulator/device use is forbidden in this phase.
Next planned milestone: **UX-02 = cumulative 10/100**; not implemented now.

## Original implementation validation and handoff (before independent audit/R1)

Toolchain: existing JBR, SDK and Gradle home under C:\Android. Every invocation is
offline, no-daemon, max-workers=2, Kotlin in-process. Final fresh Debug ran first,
then final fresh Release, both with --rerun-tasks. JUnit XML was archived before
the targeted tasks replaced Gradle's working reports.

| Actual run | Suites | Tests | Failures | Errors | Skipped | Native exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full Debug, final hardened source | 133 | 2465 | 0 | 0 | 0 | 0 |
| Full Release, same source, after Debug | 133 | 2465 | 0 | 0 | 0 | 0 |
| Ingestion targeted Debug | 4 | 108 | 0 | 0 | 0 | 0 |
| Ingestion targeted Release | 4 | 108 | 0 | 0 | 0 | 0 |
| UX-01 targeted Debug | 1 | 4 | 0 | 0 | 0 | 0 |
| UX-01 targeted Release | 1 | 4 | 0 | 0 | 0 | 0 |

2465 = published 2353 + **112 new tests** per variant. New suite counts:
AlpacaDatasetParserTest=69, MinuteBarCanonicalizerTest=21,
OfflineDatasetBatchIngestorTest=15, DatasetIngestionIsolationTest=3,
VelaStatusOverviewTest=4. The existing domain isolation suite still has four tests;
one consumer-allowlist assertion was narrowly extended, not removed or skipped.

Coverage includes q/t/b/u, strict lexical grammar/exponents/leading zeros, exact
decimals and missing fields, nanos/offsets/negative epochs, source separation,
safe invalid/control/unknown outcomes, material-field policy, canonical OHLCV,
parent/lineage and availability, duplicates and transport permutations, explicit
conflicts, bounds/overflow, real temporary SQLite persistence and exact rollback,
high-water/reopen/integrity, and truthful/read-only UX structure. No sleep-based
concurrency or real transport test is introduced.

An initial development command split an unquoted Gradle property incorrectly in
PowerShell and stopped before compilation/tests. It was corrected in an external
validation helper. A preliminary 2464-test Debug pass preceded the final safe
Unicode diagnostic hardening/regression; it is not substituted for the 2465-test
final runs above. No code/test file changed after those final runs.

Safety scan exited 0: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**.

| Lint run | Native exit | Errors | Warnings | Information | Added by phase | New-file findings |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| lintDebug | 1 | 1 | 15 | 1 | 0 | 0 |
| lintRelease | 1 | 1 | 15 | 1 | 0 | 0 |

**Global lint is NOT green.** The unchanged error is NewApi at core/Symbols.kt:40.
Compared with the older FIX2 XML, the current reports additionally show OldTargetApi
in unchanged app/build.gradle.kts and ModifierParameter in the preexisting untracked
VelaShowcaseComponents.kt. Those are not attributed to this phase: fresh lint on
the exact required published baseline plus byte-identical showcase copies reproduces
all findings. Baseline/final issue multisets match exactly by ID, severity, message
and every normalized file/line/column, for both variants; added=0, removed=0.
lintAnalyzeDebug/Release and unit-test analyses ran; AndroidTest lint analysis is
static analysis only, not an instrumentation/device execution. No suppressions,
lint baseline/configuration, dependency or SDK-version edits were introduced.

git diff --check passes. A separate UTF-8 check includes all untracked task files:
no trailing whitespace or missing final newline. The code/test SHA-256 manifest
still matches the final tested inputs after all builds. Documentation was completed
after validation; no production/test edit followed the final suites.

Implementation scope is 16 paths: seven new production files, one existing Home
file with a single card insertion, six new test/fixture files, one existing
isolation test and this report. No dependency, build configuration, domain value,
storage implementation, V1 DDL, Room schema, migration or operational parser edit.

Local evidence: C:\Android\audits\phase-3a4-implementation-20261114. It contains
per-invocation task/exit/time records, complete logs, archived XML, source hashes,
safety output and lint XML/comparison. The matched-baseline snapshot is created by
git archive of the exact required commit plus copies of the three unchanged user
showcases and local SDK settings, with no repository/index/branch mutation.

All implementation fixtures are fixed offline inputs; persistence tests use newly
created temporary file-backed SQLite JDBC databases only. No Android tests,
emulator/device command, real WebSocket, broker GET/POST, installed DB, historical
import, ML training or trading action is executed by this phase.

Remaining risks: complete provider-field fidelity and durable quarantine require
future reviewed schema/version work; no live feed quality/latency guarantee, no
arbitrary incremental-history merge, no large-volume performance claim, no device
runtime/UX certification. The parser is a deliberately small bounded grammar and
needs the independent final audit before publication or later collector wiring.

NEXT: one independent 3.a.4 audit/publication. Do not start 3.a.5.

## Final implementation-only Git state

HEAD = local origin/main = `3198ac4dee56fd8a89451bb5577b7b33e43e1bb6`.
Staging remains empty; stage=0, commit=0, push=0. All 16 legitimate phase paths are
left unstaged/untracked for the separately requested independent audit/publication.
The only previously tracked production change is one Home card call. The other
tracked change is the narrow domain-isolation test allowance. Domain/storage,
operational Room v9 and its exported schema, operational parser/clients, execution
guards, AppState and navigation routes remain unchanged. No migration or V1 DDL edit.

The three preexisting untracked user showcases were neither edited nor staged:

| File | Preserved SHA-256 |
| --- | --- |
| VelaShowcaseComponents.kt | A36707DB0FAF4E98FCC704DDCF917D5966E37E691AA4D2EA5C510AB5BA13B4FD |
| VelaShowcaseFixtures.kt | 825D97E44019A0D5E13569C01F5307E5E807BCFD17141D3DEADEB265DFB449E6 |
| VelaShowcaseScreen.kt | 67102DED38C760E05B1436945FE789CF406276D931CAC1CF0CD9A05D3DA3070F |

## 3.a.4-R1 — independent audit findings remediation

R1 verdict: **PASS_3A4_R1_REMEDIATION_IMPLEMENTED**. This is an implementation and
host-validation result, not publication approval. The independent audit's
**BLOCKED_3A4_PUBLICATION** remains the recorded status of the audited sources until
an independent follow-up verification. Sections above describe the original
implementation; where they differ, this section describes the current sources.

Audit source: `C:\Android\audits\phase-3a4-independent-audit-20261114\audit-report.md`.
Findings: CRITICAL=0, HIGH=1, MEDIUM=1, LOW=1, INFORMATIONAL=4. R1 corrects H1, M1
and L1. I1–I4 remain open, stated limitations.

### R1 timeline

- 2026-11-14: regressions reproduced, correction written, full Debug/Release passed
  (2495 each). The run stopped during targeted ingestion Release; targeted UX, lint
  and this report were not completed. Those results are not used as final evidence.
- 2026-11-27: correction reviewed; three regression methods (four executions) added;
  no production file changed; all gates below re-run on the final code.

### H1 (HIGH) — partial history could supersede committed history

Audit description: supplied receipts were checked for existence, not for completeness
or currency. Affected: `OfflineDatasetBatchIngestor.kt`, `MinuteBarCanonicalizer.kt`
and the history claim in this report.

Reproduction: commit `b A`, then `u B` with history `[A]`, then `u A` with history
`[A]`. The third call returned committed, stored its raw receipt and advanced the
high-water, but created no revision: the head stayed at B. This happened within one
session and across sessions. The complete-history control produced revision 2.

Root cause: the new A compared equal to the supplied old A and was deduplicated, so
only revision 0 was proposed. The store accepted it as an idempotent retry. Parent
and lineage guards examine only proposed revisions.

Fix: `MarketDatasetStore.append(batch, MarketReplayContext)`, used by the ingestor.
All checks run inside the existing append transaction:

1. Every supplied prior receipt must equal a persisted receipt
   (`HISTORY_NOT_PERSISTED`).
2. For each one-minute bar identity present in supplied or new evidence, every
   persisted BAR/BAR_UPDATE receipt with `availableAt <= cutoff` must be in the
   supplied history or the batch. This includes duplicates and earlier deferred
   updates that have no revision yet.
3. Every persisted revision visible at the cutoff must be reproduced identically,
   numbered contiguously from 0, with its predecessor and parent content fingerprint
   verified.
4. A new bar receipt is rejected when its identity already has a committed revision
   later than the cutoff.

Checks 2–4 run after the inserts and before COMMIT. Failure returns
`HISTORY_INCOMPLETE_OR_STALE` (storage `HISTORY_INCOMPLETE`) with
`appendResult = null`, and rolls back session registration, receipts, revisions,
lineage, flags and high-water. Nothing is invented or repaired. `candidates` may
still list proposed bars; they are not evidence of commitment.

Persisted-history authority: committed evidence, not the caller's list, decides
whether history is complete. Complete history (any input order) proceeds normally:
A → B → A appends revision 2 whose parent is the content fingerprint of B.

New read-only queries: caller-supplied receipts and per-session high-water cannot
prove cross-session completeness, and the published store had no way to enumerate
evidence for one logical bar. The added statements are bounded SELECTs. Their
equality predicates match the columns of the existing `raw_series_time` index and of
the `canonical_revisions` unique key; query plans were not measured. No DDL, index or
trigger changed.

Retry semantics:

- An identical retry at its original cutoff stays idempotent, including a later
  operation replayed with its history after a newer head exists.
- The same receipts presented at a cutoff that reaches a later revision are rejected;
  superseded content is never acknowledged as current.
- **Known limit:** if a later operation committed evidence with `availableAt` inside
  an earlier operation's cutoff, a verbatim retry of the earlier operation is
  rejected. Resubmitting it with that evidence as history succeeds with no new rows.
  V1 records no operation ledger; changing this needs a separate design/schema
  decision, which R1 does not take.

Other limits of this correction:

- A bar identity whose visible evidence cannot fit the 512-item bound cannot be
  proven complete and fails closed through this boundary.
- The one-argument `append(batch)` keeps its published low-level semantics and does
  not run coverage checks. A future writer of canonical bars must use the ingestor or
  supply a replay context. No production consumer exists today.
- The new queries ran only on host JDBC SQLite. The Android adapter was reviewed as
  source (`beginTransactionNonExclusive`) but not executed; earlier 3.a.3 Android
  runtime evidence does not cover these queries.

### M1 (MEDIUM) — context list copied before its limit

Affected: `DatasetIngestionModels.kt`, `AlpacaDatasetParser.kt`. Root cause: the
constructor copied the whole list before the 128 limit was applied.

Fix: `DatasetInputFrame` reads the count first. An oversized frame keeps
`contextCount`, sets `contextLimitExceeded` and copies nothing; the parser and batch
reject it with `LIMIT_EXCEEDED`, without truncation. Accepted lists are still
defensive immutable copies. Impact: the diagnostic of an oversized frame carries no
receipt position or ordinal, because its contexts are not read.

### L1 (LOW) — identical diagnostics for different rejected batches

Affected: `OfflineDatasetBatchIngestor.kt`. Root cause: batch rejection hashed a
constant string and carried no counts or reference.

Fix: batch diagnostics hash the frame and history counts plus, for at most 128
frames, each text length, context count and a shared 16384 code-unit text prefix.
They add `DatasetRejectedBatchSummary` (exact rejected counts, inspected amounts,
truncation flag) and the first context reference when available. No payload text is
exposed. Limit: batches that differ only beyond the inspected prefix, with equal
counts and lengths, share a fingerprint; `summaryTruncated` shows the bound applied.

### Regression tests

`DatasetIngestionRemediationTest`: 34 executions per variant, using disposable
file-backed JDBC databases. No existing assertion was removed or weakened.

| Required case | Test (abbreviated) |
| --- | --- |
| A → B → incomplete A, same and cross session | omitted committed head cannot acknowledge a return to old content |
| A → B → A with complete history | complete cross batch history appends the reversal |
| Superseded content retried as current | superseded content cannot be retried as current state |
| Legitimate retry | identical historical / reordered / identical later operation retry |
| Retry limit above | verbatim retry needs evidence later committed inside its cutoff |
| Repeated provider content | same content repeated original; repeated latest update |
| Out-of-order input | reordered identical operation; reversed supplied history |
| Late or deferred correction | deferred persisted update cannot be omitted |
| Duplicate raw coverage | coverage includes duplicate raw receipts |
| Parent mismatch, missing predecessor | parent fingerprint mismatch and missing predecessor |
| Interrupted batch, rollback | interrupted late correction (4 tables); coverage query failure |
| Concurrent writer | intervening writer observed inside append transaction |
| Close/reopen then stale history | close reopen retains persisted history authority |
| No lookahead at cutoff | nanosecond historical cutoff; new receipt behind committed head |
| Bounds and read-only queries | large persisted prefix; replay context bounds; select only |
| M1 | oversized lazy contexts (parser and batch); bounded copy |
| L1 | distinct, stable, bounded overflow diagnostics |

Failure before correction: on 2026-11-14 the first four executions (H1 twice, M1,
L1) failed 4/4 before the fix. On 2026-11-27, disabling only the coverage call in a
disposable source copy made 13 of the 34 executions fail. The audit's independent
history probe, re-run on 2026-11-14 against production sources byte-identical to the
current ones, reported 3 scenarios and 0 unsafe outcomes.

### Retained invariants and scope

Exact decimal lexemes, nanosecond times, source and receipt identity, idempotency,
revision lineage, append-only storage, transactional rollback, deterministic
canonicalization, historical `availableAt` and no-lookahead rules are unchanged.

Market schema V1 is unchanged (7 tables, 7 indexes, 16 triggers;
`MarketDatasetSchema.kt` has no diff, so its fingerprint is unchanged). Operational
Room remains v9 with no diff in its sources or exported schemas. No migration, legacy
import or build change.

Unlike the original implementation, R1 edits published storage code:
`MarketDatasetStore.kt` (replay overload and checks) and `MarketSql.kt` (two error
codes and `MarketReplayContext`). Unpublished scope is now 19 phase paths: the
original 16 plus those two files and `DatasetIngestionRemediationTest.kt`. Four of
the original 16 changed since the audit: the parser, ingestion models, batch
ingestor and this report.

UX-01 files are unchanged since the audit: **Estado de VELA** is retained at
**5/100**. UX-02 and the Alpaca Settings section were not changed.

### R1 validation (2026-11-27, offline, final code)

| Run | Suites | Tests | Failures | Errors | Skipped | Exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 134 | 2499 | 0 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 134 | 2499 | 0 | 0 | 0 | 0 |
| Ingestion targeted Debug | 5 | 142 | 0 | 0 | 0 | 0 |
| Ingestion targeted Release | 5 | 142 | 0 | 0 | 0 | 0 |
| UX-01 targeted Debug | 1 | 4 | 0 | 0 | 0 | 0 |
| UX-01 targeted Release | 1 | 4 | 0 | 0 | 0 | 0 |

2499 = 2465 audited + 34 new. All 2465 audited test case names are present in both
variants. Targeted runs forced real test execution and are subsets of the full runs.

Safety scan: **allowed_phase2v_submit=11, suspicious=0, forbidden=0**. Its first
launch failed in the validation harness before scanning (`powershell -File` leaves
`$PSScriptRoot` empty in the parameter default); it was re-run in-session with the
scanner unchanged.

| Lint | Exit | Errors | Warnings | Information | Added | Removed |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| lintDebug | 1 | 1 | 15 | 1 | 0 | 0 |
| lintRelease | 1 | 1 | 15 | 1 | 0 | 0 |

**Global lint is NOT green.** The known error is NewApi at `core/Symbols.kt:40`.
Findings were compared with the matched published baseline by ID, severity, message
and locations. No suppression was added. `git diff --check` exited 0.

Preservation: 483 files of original audit evidence match their recorded SHA-256; the
three showcase files match theirs. HEAD and the local `origin/main` ref are
`3198ac4dee56fd8a89451bb5577b7b33e43e1bb6` (no fetch). Staging is empty; nothing was
committed or pushed. A local `.claude/settings.json` appeared untracked during the
2026-11-27 session; it is outside phase scope and must not be staged.

No emulator, instrumentation, installation, broker call, network ingestion, ML
training, operational database access or Paper/REAL action was performed.

Evidence: `C:\Android\audits\phase-3a4-r1-completion-20261127` (final runs, mutation
check, `final-result.json`, hashes) and
`C:\Android\audits\phase-3a4-r1-remediation-20261114` (original red run and probe).

NEXT: independent 3.a.4-R1 verification and controlled publication. Only afterwards,
3.a.5 and UX-02 (cumulative 10/100).

## 3.a.4-R1 verification audit (2026-11-27)

**Independence:** this verification was performed by the same assistant session that
completed R1 and wrote the section above. It re-derived evidence from the sources,
new adversarial probes and a clean clone, but it is not a second-reviewer sign-off.

Decisions: H1, M1 and L1 are resolved. No CRITICAL or HIGH finding is open.

### Historical retry contract of the ingestion API

- **Unchanged evidence:** when persisted evidence for the operation's bars at its
  cutoff is the same as when it committed, an identical retry succeeds and writes no
  rows.
- **Changed evidence:** the replayed request is rejected with `HISTORY_INCOMPLETE`
  and writes nothing. This is a rejection, not a successful retry. A request that
  supplies the newer evidence as history can succeed.

The ingestion API is introduced by 3.a.4. The retry behaviour of the published
one-argument `append(batch)` is unchanged.

### Write trust boundary

| Entry point | Guarantees | Does not guarantee |
| --- | --- | --- |
| `append(batch)` | Immutable receipts and revisions, contiguous sequence and high-water, predecessor chain, lineage identity, atomic rollback | History completeness; that values derive from evidence; lineage event time or type |
| `append(batch, replay)` | The above, plus coverage of persisted evidence and revisions visible at the cutoff | That proposed revisions come from the canonicalizer, or that none is omitted |
| `OfflineDatasetBatchIngestor` | Strict parsing, canonical derivation and replay coverage | Provider completeness or fidelity |

**Mandatory rule for 3.a.5:** a collector or any other writer of dataset evidence must
write only through `OfflineDatasetBatchIngestor`, or a reviewed successor that
derives revisions with the canonicalizer and supplies a replay context. It must not
call the one-argument `append` for bar data. Current isolation tests reject new
consumers; a change that relaxes them must add tests enforcing this rule.

### Verification findings

| ID | Severity | Location, impact and proof | Disposition |
| --- | --- | --- | --- |
| V1 | MEDIUM | `MarketDatasetStore.append`: accepts a correctly chained revision not supported by new evidence, or with lineage from another minute (probes). A bad revision cannot be removed and blocks later ingestion of that bar. | Behaviour of the published 3.a.3 path, unchanged here; no documented storage invariant is violated; no production caller. Accepted under the rule above. |
| V2 | LOW | Canonicalizer and store: duplicate evidence that would change a committed revision's representative (earlier availability, or tied times from an earlier-sorting session) is rejected with `REVISION_CONFLICT` and not stored (probe). | Fails closed. Resolve before a multi-session collector. |
| V3 | LOW | Canonicalizer: an original `b` redelivered after an update, or a `u` ordered before its `b` at equal availability, rejects the whole batch (probe). | Fails closed. Resolve in the 3.a.5 collector design. |
| V4 | LOW | Tests: removing the stored-revision coverage check leaves the 49 ingestor and R1 tests green; only an audit probe with a directly appended revision detects it. | The check works. Add a regression test in 3.a.5. |
| V5 | INFORMATIONAL | Android: the new SELECTs have not run on Android SQLite. | Runtime validation requires later device authorization. |
| V6 | INFORMATIONAL | Input bounds assume the caller does not mutate collections during a call; diagnostics carry the caller's session ID, whose length the published domain does not bound. | Accepted. |

I1–I4 of the first audit also remain.

### Probes and mutation checks (disposable clone, not part of the sources)

- 500 randomized histories: 3963 commits and 3037 rejections; none of 1121 attempts
  omitting visible evidence committed; each commit matched a full replay of persisted
  evidence; 3195 unchanged-history retries wrote nothing and 768 changed-history
  retries were rejected without writes.
- Published storage invariants held against conflicting, forked, skipped,
  retroactive, unlinked and destructive direct writes.
- 100000 mutated parser inputs raised no uncaught exception.
- Failing tests with one check removed: all replay coverage 13; persisted-history 1;
  raw coverage 4; future head 1; stored-revision coverage 0 (see V4).

### Android static review

The added statements use equality and range comparisons, `IN`, `ORDER BY` and a
bound `LIMIT`. Arguments are text-bound, as in the host adapter, and compared with
typed columns. Cursors are closed, checks run inside the non-exclusive (immediate)
transaction and failures roll back. `minSdk` is 29. No definite incompatibility was
found by reading the code. Neither SQLite 3.39.2 nor any Android runtime executed
these queries, and the earlier Android R1 result is not extended to them.

### Verification validation and verdict

Run in a clean clone of the published baseline plus exactly the 19 phase files,
without showcase files, local assistant settings or `local.properties`. Production
and test files are identical to those published; only this report section changed
after the runs.

| Run | Suites | Tests | Failures | Errors | Skipped | Exit |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full Debug, `--rerun-tasks` | 134 | 2499 | 0 | 0 | 0 | 0 |
| Full Release, `--rerun-tasks` | 134 | 2499 | 0 | 0 | 0 | 0 |
| Ingestion targeted Debug | 5 | 142 | 0 | 0 | 0 | 0 |
| Ingestion targeted Release | 5 | 142 | 0 | 0 | 0 | 0 |
| UX-01 targeted Debug | 1 | 4 | 0 | 0 | 0 | 0 |
| UX-01 targeted Release | 1 | 4 | 0 | 0 | 0 | 0 |

All 2465 previously audited test case names are present. Safety scan:
**allowed_phase2v_submit=11, suspicious=0, forbidden=0**.

lintDebug and lintRelease each exit 1 with 1 error, 14 warnings and 1 information
item. Against the matched baseline, 0 findings were added; the only one absent is the
`ModifierParameter` warning of the excluded showcase file. The error remains NewApi
at `core/Symbols.kt:40`: **global lint is NOT green.** No suppression was added.
`git diff --check` passes.

Market schema V1 and Room v9 are unchanged. UX/UI cumulative progress stays at
**5/100**; no visual or accessibility validation on Android is claimed. No emulator,
device, broker, stream, collector, training or operational database action occurred.

Verdict: **READY_3A4_R1_TO_PUBLISH**, subject to the independence limit stated above.
Evidence: `C:\Android\audits\phase-3a4-r1-audit-20261127`.

NEXT (planned, not started): 3.a.5 Collector Sessions & Quality, including the V1
rule, the V2–V4 follow-ups, and UX-02 beginner-friendly data quality status using
actual quality state only (cumulative target 10/100).
