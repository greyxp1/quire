package dev.grey.quire.stats

import dev.grey.quire.data.SpeedSample
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

const val IDLE_MS = 90_000L
const val DEFAULT_WPM = 250.0
const val MIN_WPM = 30.0
const val MAX_WPM = 1200.0

// Scrolling is discrete, so speed is judged over windows long enough to span several screens.
private const val WINDOW_MS = 120_000L
private const val MIN_WINDOW_MS = 10_000L

// Scroll events closer than this belong to one gesture. A gesture that covers more than
// LEAP_WORDS faster than MAX_WPM is skimming, and falling back more than BACK_WORDS is rereading.
private const val GESTURE_GAP_MS = 1_000L
private const val LEAP_WORDS = 600.0
private const val BACK_WORDS = 300.0

/**
 * Measures active reading time and natural forward reading from scroll positions in words.
 * Time is only counted between events less than [IDLE_MS] apart. Words count once a window
 * closes, and only when the window's speed lies between [MIN_WPM] and [MAX_WPM].
 */
class ReadingTracker {
    var activeMs = 0L
        private set
    var readingMs = 0L
        private set
    var wordsRead = 0L
        private set
    var running = false
        private set

    private var lastActivity = 0L
    private var windowMs = 0L
    private var windowStart = 0.0
    private var furthest = 0.0

    private var last = 0.0
    private var lastMove = 0L
    private var gestureStart = 0.0
    private var gestureFurthest = 0.0
    private var gestureAt = 0L
    private var skipping = false

    fun reset() {
        activeMs = 0
        readingMs = 0
        wordsRead = 0
    }

    fun resume(now: Long, words: Double) {
        running = true
        lastActivity = now
        restart(now, words)
    }

    fun pause(now: Long) {
        if (!running) return
        tick(now)
        close()
        running = false
    }

    /** Any touch shows the reader is still there. */
    fun touch(now: Long) {
        if (running) tick(now)
    }

    fun move(now: Long, words: Double) {
        if (!running) return
        if (!tick(now)) return restart(now, words)
        if (now - lastMove > GESTURE_GAP_MS) {
            gestureStart = last
            gestureFurthest = furthest
            gestureAt = now
            skipping = false
        }
        last = words
        lastMove = now
        val leap = words - gestureStart > LEAP_WORDS &&
            (words - gestureStart) / max(now - gestureAt, 1) * 60_000 > MAX_WPM
        when {
            skipping -> restart(now, words)
            leap -> {
                // Only reading before the skip counts.
                furthest = min(furthest, gestureFurthest)
                close()
                restart(now, words)
                skipping = true
            }
            words < furthest - BACK_WORDS -> {
                close()
                restart(now, words)
            }
            else -> furthest = max(furthest, words)
        }
        if (windowMs >= WINDOW_MS) close()
    }

    /** A deliberate jump such as a link or contents entry, landing at [words]. */
    fun jump(now: Long, words: Double) {
        if (!running) return
        tick(now)
        close()
        restart(now, words)
    }

    /** Adds the time since the last event, or ends the window when the reader went idle. */
    private fun tick(now: Long): Boolean {
        val gap = now - lastActivity
        lastActivity = now
        if (gap <= IDLE_MS) {
            windowMs += max(gap, 0)
            return true
        }
        close()
        return false
    }

    private fun close() {
        activeMs += windowMs
        val words = furthest - windowStart
        if (windowMs >= MIN_WINDOW_MS && words / windowMs * 60_000 in MIN_WPM..MAX_WPM) {
            readingMs += windowMs
            wordsRead += words.roundToLong()
        }
        windowMs = 0
        windowStart = furthest
    }

    private fun restart(now: Long, words: Double) {
        windowStart = words
        furthest = words
        last = words
        lastMove = now
        gestureStart = words
        gestureFurthest = words
        gestureAt = now
    }
}

private const val DAY_START_HOUR = 6L

/** The date whose reading day contains [at]. Days start at 6 AM, so late-night reading counts toward the evening before. */
fun readingDay(at: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    // Wall-clock arithmetic keeps the boundary at 6 AM local time across daylight saving changes.
    LocalDateTime.ofInstant(Instant.ofEpochMilli(at), zone).minusHours(DAY_START_HOUR).toLocalDate()

private const val SPEED_DECAY = 0.85
private const val MIN_SPEED_MS = 120_000L

/**
 * Words per minute from samples ordered newest first. Newer sessions weigh more, and the
 * result is null until the samples cover [MIN_SPEED_MS] of reading.
 */
fun weightedWpm(samples: List<SpeedSample>): Double? {
    if (samples.sumOf { it.ms } < MIN_SPEED_MS) return null
    var words = 0.0
    var ms = 0.0
    var weight = 1.0
    for (s in samples) {
        words += s.words * weight
        ms += s.ms * weight
        weight *= SPEED_DECAY
    }
    return words / ms * 60_000
}

/** This book's speed, else the speed across all books, else [DEFAULT_WPM]. */
fun readingSpeed(book: List<SpeedSample>, all: List<SpeedSample>) = weightedWpm(book) ?: weightedWpm(all) ?: DEFAULT_WPM

fun minutesLeft(words: Double, wpm: Double) = max(words, 0.0) / wpm

/** Formats minutes as "45 min", "2 h" or "2 h 5 min", rounding up so unfinished reading never shows 0. */
fun formatMinutes(minutes: Double): String {
    val total = ceil(minutes - 1e-9).toLong().coerceAtLeast(0)
    val h = total / 60
    val m = total % 60
    return when {
        h == 0L -> "$m min"
        m == 0L -> "$h h"
        else -> "$h h $m min"
    }
}
