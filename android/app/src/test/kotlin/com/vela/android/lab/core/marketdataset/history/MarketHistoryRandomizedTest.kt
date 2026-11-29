package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import java.nio.file.Path
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Seeded, deterministic differential check. Datasets are written only through the validated ingestor with arbitrary
 * declared availabilities, including ones earlier than stored evidence. An independent oracle filters the written
 * receipts by high-water and availability and canonicalizes them; every snapshot read must equal it, forever.
 */
class MarketHistoryRandomizedTest {
    @TempDir lateinit var temp: Path

    private class Pinned(val history: SnapshotHistory, val highWater: Map<String, Long>, val cutoff: MarketTimestamp)

    private fun oracle(written: List<RawMarketEventEnvelope>, pinned: Pinned, position: MarketTimestamp): List<CanonicalMarketBar> {
        val effective = minOf(position, pinned.cutoff)
        return written.filter { it.ingestPosition.sequence.value <= (pinned.highWater[it.ingestPosition.session.value] ?: -1L) &&
            it.availableAt <= effective }.groupBy { it.eventTime }.values.flatMap { minute ->
            val replay = MinuteBarCanonicalizer(iexConfig).canonicalize(minute, effective)
            assertTrue(replay.quarantine.isEmpty())
            replay.bars
        }.sortedWith(BAR_ORDER)
    }

    @Test fun `snapshots stay immutable and equal to a pinned replay while the dataset keeps changing`() {
        var commits = 0; var snapshots = 0; var behind = 0; var positions = 0
        for (seed in 0 until 40) {
            val random = Random(seed)
            HistoryRig(temp, "random-$seed").use { rig ->
                val repository = rig.repository()
                val pinned = ArrayList<Pinned>()
                var clock = 100L
                repeat(30) { step ->
                    val context = "seed=$seed step=$step"
                    clock += random.nextLong(0, 30)
                    val newest = rig.written.maxOfOrNull { it.availableAt.epochSecond } ?: 100L
                    val declared = if (random.nextInt(4) == 0) maxOf(60L, newest - random.nextLong(1, 60)) else maxOf(clock, newest)
                    val minute = random.nextLong(0, 3)
                    val head = rig.written.lastOrNull { it.eventTime == stamp(minute * 60) }
                    val close = if (head != null && random.nextBoolean()) (head.payload as RawMarketPayload.Bar).close.text
                        else listOf("2", "2.5", "3")[random.nextInt(3)]
                    val type = if (head == null || random.nextInt(6) == 0) "b" else "u"
                    val result = rig.attempt(bar(type, close, time = minuteText(minute)), declared,
                        listOf("A", "B", "C")[random.nextInt(3)])
                    if (result.committed) { commits++; if (declared < newest) behind++ }
                    if (rig.written.isNotEmpty() && random.nextInt(5) == 0) {
                        val cutoff = stamp(maxOf(60L, declared - random.nextLong(-40, 80)))
                        when (val captured = repository.capture(request(cutoff = cutoff))) {
                            is HistoryResult.Complete -> {
                                val water = captured.value.snapshot.spec.scope.highWater.associate { it.session.value to it.sequence.value }
                                pinned += Pinned(captured.value, water, cutoff); snapshots++
                            }
                            else -> captured.assertUnavailable(HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
                        }
                    }
                    for (each in pinned.takeLast(2)) {
                        val reloaded = repository.load(each.history.snapshot).value()
                        assertEquals(each.history.snapshot, reloaded.snapshot, context)
                        assertEquals(each.history.evidence, reloaded.evidence, context)
                        assertEquals(oracle(rig.written, each, each.cutoff), reloaded.bars, context)
                        val position = stamp(random.nextLong(0, clock + 100))
                        assertEquals(oracle(rig.written, each, position), reloaded.revisionsAsOf(position), "$context at $position")
                        val replay = reloaded.replayClock(stamp(0))
                        replay.seek(stamp(clock + 100)); replay.seek(position)
                        assertEquals(oracle(rig.written, each, position), replay.state().revisions, context)
                        positions++
                    }
                }
                for (each in pinned) {
                    val reloaded = repository.load(each.history.snapshot).value()
                    assertEquals(each.history.bars, reloaded.bars, "seed=$seed")
                    assertEquals(oracle(rig.written, each, each.cutoff), reloaded.bars, "seed=$seed")
                }
                val sweep = SemanticIntegritySweep(rig.open(), unitsPerStep = 3).run(10_000).value()
                assertEquals(if (rig.written.isEmpty()) SweepStatus.EMPTY else SweepStatus.CLEAN, sweep.status,
                    "seed=$seed ${sweep.findings.map { it.reason }}")
            }
        }
        println("HISTORY_RANDOM commits=$commits snapshots=$snapshots behindWrites=$behind checkedPositions=$positions")
        assertTrue(commits > 400 && snapshots > 100 && behind > 40 && positions > 600,
            "commits=$commits snapshots=$snapshots behind=$behind positions=$positions")
    }
}
