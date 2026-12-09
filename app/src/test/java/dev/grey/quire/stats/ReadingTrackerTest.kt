package dev.grey.quire.stats

import dev.grey.quire.data.SpeedSample
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ReadingTrackerTest {
    private val second = 1_000L

    /** Scrolls a screen of [words] every [every] ms for [screens] screens, starting at [start]. */
    private fun ReadingTracker.read(start: Long, from: Double, screens: Int, words: Double = 250.0, every: Long = 60 * second): Pair<Long, Double> {
        var t = start
        var w = from
        repeat(screens) {
            t += every
            w += words
            move(t, w)
        }
        return t to w
    }

    @Test
    fun steadyReadingCountsTimeWordsAndSpeed() {
        val tracker = ReadingTracker()
        tracker.resume(0, 0.0)
        val (end, _) = tracker.read(0, 0.0, 10)
        tracker.pause(end)
        assertEquals(600 * second, tracker.activeMs)
        assertEquals(600 * second, tracker.readingMs)
        assertEquals(2500L, tracker.wordsRead)
    }

    @Test
    fun idleTailIsNotCounted() {
        val tracker = ReadingTracker()
        tracker.resume(0, 0.0)
        val (t, w) = tracker.read(0, 0.0, 2)
        // Away for ten minutes, then back to reading.
        val back = t + 10 * 60 * second
        tracker.move(back, w + 250)
        val (end, _) = tracker.read(back, w + 250, 2)
        tracker.pause(end)
        assertEquals(240 * second, tracker.activeMs)
        assertEquals(1000L, tracker.wordsRead)
    }

    @Test
    fun touchesKeepSlowPagesActive() {
        val tracker = ReadingTracker()
        tracker.resume(0, 0.0)
        tracker.touch(80 * second)
        tracker.move(160 * second, 400.0)
        tracker.pause(160 * second)
        assertEquals(160 * second, tracker.activeMs)
        assertEquals(400L, tracker.wordsRead)
    }

    @Test
    fun jumpsAndSkimmingDoNotCountAsReading() {
        val tracker = ReadingTracker()
        tracker.resume(0, 0.0)
        var (t, w) = tracker.read(0, 0.0, 2)
        // A contents jump far ahead.
        tracker.jump(t + second, 50_000.0)
        t += second
        w = 50_000.0
        // Two more screens, then a fling through 3000 words in under a second.
        tracker.read(t, w, 2).let { (nt, nw) -> t = nt; w = nw }
        for (i in 1..10) tracker.move(t + i * 80, w + i * 300)
        t += 800
        w += 3000
        tracker.read(t, w, 2).let { (nt, nw) -> t = nt; w = nw }
        // Paging back to reread.
        tracker.move(t + second, w - 2000)
        tracker.read(t + second, w - 2000, 2).let { (nt, _) -> t = nt }
        tracker.pause(t)
        assertEquals(4 * 500L, tracker.wordsRead)
    }

    @Test
    fun implausibleSpeedsKeepTimeButNotWords() {
        val tracker = ReadingTracker()
        tracker.resume(0, 0.0)
        // 1500 words per minute in steady small steps.
        val (t, w) = tracker.read(0, 0.0, 24, words = 250.0, every = 10 * second)
        tracker.pause(t)
        assertEquals(240 * second, tracker.activeMs)
        assertEquals(0L, tracker.wordsRead)
        // Four minutes on one page, touching it now and then.
        tracker.resume(t + 1, w)
        repeat(4) { tracker.touch(t + 1 + (it + 1) * 60 * second) }
        tracker.pause(t + 1 + 240 * second)
        assertEquals(480 * second, tracker.activeMs)
        assertEquals(0L, tracker.wordsRead)
    }

    @Test
    fun speedPrefersBookThenAllThenDefault() {
        val minute = 60_000L
        assertEquals(DEFAULT_WPM, readingSpeed(emptyList(), emptyList()), 0.0)
        assertEquals(300.0, readingSpeed(emptyList(), listOf(SpeedSample(900, 3 * minute))), 1e-9)
        assertEquals(200.0, readingSpeed(listOf(SpeedSample(600, 3 * minute)), listOf(SpeedSample(900, 3 * minute))), 1e-9)
        // Too little reading in this book falls back to the overall speed.
        assertEquals(300.0, readingSpeed(listOf(SpeedSample(100, minute)), listOf(SpeedSample(900, 3 * minute))), 1e-9)
    }

    @Test
    fun recentSessionsWeighMore() {
        val minute = 60_000L
        val wpm = weightedWpm(listOf(SpeedSample(3000, 10 * minute), SpeedSample(1000, 10 * minute)))!!
        assertEquals((3000 + 0.85 * 1000) / (10 + 0.85 * 10), wpm, 1e-9)
    }

    @Test
    fun timeLeftRoundsUpAndFormats() {
        assertEquals(12.0, minutesLeft(3000.0, 250.0), 1e-9)
        assertEquals(0.0, minutesLeft(-10.0, 250.0), 1e-9)
        assertEquals("0 min", formatMinutes(0.0))
        assertEquals("1 min", formatMinutes(0.2))
        assertEquals("12 min", formatMinutes(12.0))
        assertEquals("2 h", formatMinutes(120.0))
        assertEquals("3 h 21 min", formatMinutes(200.4))
    }

    @Test
    fun readingDaysStartAtSixInTheMorning() {
        val zone = ZoneId.of("America/Toronto")
        fun day(time: String) = readingDay(LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli(), zone)
        val dec8 = LocalDate.of(2026, 12, 8)
        // Evening and after-midnight reading merge into one day, which ends just before 6 AM.
        assertEquals(dec8, day("2026-12-08T06:00"))
        assertEquals(dec8, day("2026-12-08T23:30"))
        assertEquals(dec8, day("2026-12-09T02:00"))
        assertEquals(dec8, day("2026-12-09T05:59:59.999"))
        assertEquals(dec8.plusDays(1), day("2026-12-09T06:00"))
        // Clocks spring forward at 2 AM here, and the day still turns at 6 AM local time.
        assertEquals(LocalDate.of(2026, 3, 7), day("2026-03-08T05:59"))
        assertEquals(LocalDate.of(2026, 3, 8), day("2026-03-08T06:00"))
    }
}
