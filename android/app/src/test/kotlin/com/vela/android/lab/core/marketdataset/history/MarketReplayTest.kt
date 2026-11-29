package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Point-in-time reads and the replay clock over one verified snapshot. */
class MarketReplayTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String = "replay") = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    /** Minute 0: original at 60, correction at 120. Minute 1: known only at 300. Minute 2: original at 180. */
    private fun history(): Pair<HistoryRig, SnapshotHistory> {
        val rig = rig()
        rig.original(0, "2", at = 60); rig.update(0, "3", at = 120); rig.original(2, "2.5", at = 180)
        rig.original(1, "2.5", at = 300); rig.write(quote(), 90)
        return rig to rig.repository().capture(request(cutoff = stamp(400))).value()
    }

    private val spy get() = event().instrument
    private fun minute(value: Long) = stamp(value * 60)

    @Test fun `evidence is visible from its declared availability to the nanosecond whatever its event time`() {
        val (_, history) = history()
        assertEquals(0, history.evidenceAsOf(stamp(59, 999_999_999)).value().items.size)
        assertEquals(1, history.evidenceAsOf(stamp(60)).value().items.size)
        assertEquals(1, history.evidenceAsOf(stamp(89, 999_999_999)).value().items.size)
        assertEquals(listOf(RawMarketEventType.BAR, RawMarketEventType.QUOTE),
            history.evidenceAsOf(stamp(90)).value().items.map { it.eventType })
        // Minute 1 happened long before minute 2 but was only declared available at 300.
        assertEquals(listOf(0L, 120L), history.revisionsAsOf(stamp(299, 999_999_999)).map { it.identity.startTime.epochSecond }.distinct())
        assertEquals(listOf(0L, 60L, 120L), history.revisionsAsOf(stamp(300)).map { it.identity.startTime.epochSecond }.distinct())
    }

    @Test fun `evidence pages are stable and bound to their position`() {
        val (_, history) = history()
        val first = history.evidenceAsOf(stamp(400), limit = 2) as HistoryResult.Partial
        val second = history.evidenceAsOf(stamp(400), first.next, 2) as HistoryResult.Partial
        val last = history.evidenceAsOf(stamp(400), second.next, 2).value()
        assertEquals(history.evidence, first.value.items + second.value.items + last.items)
        history.evidenceAsOf(stamp(300), first.next).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        history.evidenceAsOf(stamp(400), limit = 501).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        val full = history.evidenceAsOf(stamp(90), limit = 2)
        assertTrue(full is HistoryResult.Complete, "completion depends only on what is visible")
    }

    @Test fun `a bar is selected as it was known without hindsight`() {
        val (_, history) = history()
        fun bar(minute: Long, position: Long) = history.barAsOf(spy, iexConfig.source, minute(minute).plusSeconds(30), stamp(position)).value()
        assertNull(bar(0, 59))
        assertEquals("2", bar(0, 60)!!.close.toString()); assertEquals("2", bar(0, 119)!!.close.toString())
        assertEquals("3", bar(0, 120)!!.close.toString())
        // The same empty answer for evidence that arrives later and for a minute that never has any.
        assertNull(bar(1, 299)); assertNull(bar(5, 299))
        assertEquals(listOf("2", "3"), history.minuteAsOf(spy, iexConfig.source, minute(0), stamp(400)).value().closes())
        assertEquals(emptyList<CanonicalMarketBar>(), history.minuteAsOf(spy, iexConfig.source, minute(0), stamp(10)).value())
    }

    @Test fun `reads outside the snapshot scope are refused`() {
        val (_, history) = history()
        val other = spy.copy(canonicalSymbol = CanonicalMarketSymbol("QQQ"), providerSymbol = ProviderMarketSymbol("QQQ"))
        history.barAsOf(other, iexConfig.source, stamp(0), stamp(400)).assertUnavailable(HistoryUnavailableReason.OUT_OF_SNAPSHOT_SCOPE)
        history.barAsOf(spy, testConfig.source, stamp(0), stamp(400)).assertUnavailable(HistoryUnavailableReason.OUT_OF_SNAPSHOT_SCOPE)
        history.barAsOf(spy, iexConfig.source, stamp(36_000), stamp(400)).assertUnavailable(HistoryUnavailableReason.OUT_OF_SNAPSHOT_SCOPE)
        history.seriesAsOf(other, iexConfig.source, MarketTimeRange(stamp(0), stamp(60)), stamp(400))
            .assertUnavailable(HistoryUnavailableReason.OUT_OF_SNAPSHOT_SCOPE)
    }

    @Test fun `series are half open ordered paged and never reveal future minutes`() {
        val (_, history) = history()
        val whole = MarketTimeRange(minute(0), minute(3))
        fun series(position: Long, range: MarketTimeRange = whole, limit: Int = 500) =
            history.seriesAsOf(spy, iexConfig.source, range, stamp(position), limit = limit)
        assertEquals(listOf("3", "2.5"), series(299).value().items.closes())
        assertEquals(listOf("3", "2.5", "2.5"), series(300).value().items.closes())
        assertEquals(listOf("3"), series(400, MarketTimeRange(minute(0), minute(1))).value().items.closes())
        val page = series(300, limit = 2) as HistoryResult.Partial
        assertEquals(listOf(0L, 60L), page.value.items.map { it.identity.startTime.epochSecond })
        assertEquals(listOf(120L), history.seriesAsOf(spy, iexConfig.source, whole, stamp(300), page.next, 2).value().items
            .map { it.identity.startTime.epochSecond })
        // At 119 only minute 0 is known: a full page is complete although the snapshot holds more.
        assertTrue(series(119, limit = 1) is HistoryResult.Complete)
        history.seriesAsOf(spy, iexConfig.source, whole, stamp(299), page.next, 2)
            .assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        assertEquals(HistorySpan(minute(0), minute(0)), history.availableAsOf(stamp(119)))
        assertEquals(HistorySpan(minute(0), minute(2)), history.availableAsOf(stamp(180)))
        assertNull(history.availableAsOf(stamp(0)))
    }

    @Test fun `the clock advances deterministically and delivers each record once`() {
        val (_, history) = history()
        val clock = history.replayClock(stamp(0))
        assertEquals(stamp(0), clock.position); assertTrue(clock.state().evidence.isEmpty())
        val seen = ArrayList<RawMarketEventEnvelope>()
        for (step in 1..14) {
            val before = clock.position
            seen += (clock.advanceBy(30) as ReplayMove.Moved).newlyVisible
            assertTrue(clock.position > before, "the clock did not advance at step $step")
        }
        assertEquals(history.evidence, seen); assertEquals(stamp(420), clock.position)
        assertTrue(clock.state().beyondSnapshotCutoff)
        assertEquals(history.bars, clock.state().revisions)
        assertEquals(listOf("3", "2.5", "2.5"), clock.state().bars.closes())
        assertEquals(ReplayMove.Refused(ReplayRefusal.BACKWARDS_REQUIRES_SEEK), clock.advanceTo(stamp(1)))
        assertEquals(stamp(420), clock.position)
        assertEquals(emptyList<RawMarketEventEnvelope>(), (clock.advanceTo(stamp(420)) as ReplayMove.Moved).newlyVisible)
    }

    @Test fun `seeking back rebuilds the earlier state exactly and keeps nothing learned later`() {
        val (_, history) = history()
        val fresh = history.replayClock(stamp(60)).state()
        val clock = history.replayClock(stamp(60))
        clock.seek(stamp(400)); assertEquals(5, clock.state().evidence.size)
        val back = clock.seek(stamp(60)) as ReplayMove.Moved
        assertTrue(back.newlyVisible.isEmpty()); assertEquals(fresh, clock.state())
        assertEquals(listOf("2"), clock.state().bars.closes())
        clock.advanceTo(stamp(300))
        assertEquals(history.replayClock(stamp(300)).state(), clock.state())
        clock.restart(); assertEquals(fresh, clock.state())
    }

    @Test fun `intervals are exact to the nanosecond and invalid ones are refused`() {
        val (_, history) = history()
        val clock = history.replayClock(stamp(59, 999_999_998))
        assertEquals(stamp(59, 999_999_999), (clock.advanceBy(0, 1) as ReplayMove.Moved).to)
        assertTrue(clock.state().evidence.isEmpty())
        assertEquals(1, (clock.advanceBy(0, 1) as ReplayMove.Moved).newlyVisible.size)
        assertEquals(stamp(60), clock.position)
        for (move in listOf(clock.advanceBy(0), clock.advanceBy(-1), clock.advanceBy(1, 1_000_000_000), clock.advanceBy(0, -1))) {
            assertEquals(ReplayMove.Refused(ReplayRefusal.NON_POSITIVE_INTERVAL), move)
        }
        assertEquals(ReplayMove.Refused(ReplayRefusal.TIME_OVERFLOW), clock.advanceBy(Long.MAX_VALUE))
        assertEquals(stamp(60), clock.position)
        assertEquals(stamp(61, 1), (history.replayClock(stamp(60, 999_999_999)).advanceBy(0, 2) as ReplayMove.Moved).to)
    }

    @Test fun `equal availability has a stable order independent of write order`() {
        fun build(name: String, order: List<Pair<String, Long>>): List<Pair<String, Long>> {
            val rig = rig(name)
            for ((session, minute) in order) rig.write(bar(time = minuteText(minute)), 600, session)
            val history = rig.repository().capture(request()).value()
            return history.replayClock(stamp(600)).state().evidence
                .map { it.ingestPosition.session.value to it.eventTime.epochSecond }
        }
        val expected = listOf("A" to 0L, "A" to 60L, "B" to 120L)
        assertEquals(expected, build("forward", listOf("A" to 0L, "A" to 1L, "B" to 2L)))
        assertEquals(expected, build("backward", listOf("B" to 2L, "A" to 0L, "A" to 1L)))
    }

    @Test fun `two clocks over a reloaded snapshot agree at every position`() {
        val (rig, history) = history()
        val reloaded = rig.repository().load(history.snapshot).value()
        for (second in listOf(0L, 60L, 90L, 120L, 180L, 299L, 300L, 400L, 900L)) {
            assertEquals(history.replayClock(stamp(second)).state(), reloaded.replayClock(stamp(second)).state(), "at $second")
        }
    }

    @Test fun `positions after the cutoff show exactly the cutoff`() {
        val rig = rig()
        rig.original(0, "2", at = 60); rig.update(0, "3", at = 120)
        val history = rig.repository().capture(request(cutoff = stamp(100))).value()
        val late = history.replayClock(stamp(10_000)).state()
        assertTrue(late.beyondSnapshotCutoff); assertEquals(listOf("2"), late.bars.closes()); assertEquals(1, late.evidence.size)
        assertFalse(history.replayClock(stamp(100)).state().beyondSnapshotCutoff)
        assertEquals("2", history.barAsOf(spy, iexConfig.source, stamp(0), stamp(10_000)).value()!!.close.toString())
    }
}
