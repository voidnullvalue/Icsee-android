package com.voidnullvalue.icseelocal.recordings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RecordingTimelineInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val day = LocalDate.parse("2026-12-01")
    private val selected = AtomicReference<LocalDateTime?>()
    private fun display() {
        val segment = RecordingSegment(RecordingIdentity("test", 0, "/whole-day", day.atStartOfDay(), day.plusDays(1).atStartOfDay()), null)
        compose.setContent { MaterialTheme { RecordingTimelineView(day, RecordingTimeline(listOf(segment)), null) { selected.set(it) } } }
    }
    @Test fun tapAndDragSelectTimestampsRatherThanFileStart() {
        display()
        val timeline = compose.onNodeWithContentDescription("Recording timeline")
        timeline.performTouchInput { click(Offset(width * .75f, height * .5f)) }
        compose.waitForIdle()
        val tapped = checkNotNull(selected.get())
        assertNear(day.atTime(18, 0), tapped)
        selected.set(null)
        timeline.performTouchInput {
            swipe(
                start = Offset(width * .75f, height * .5f),
                end = Offset(width * .125f, height * .5f),
                durationMillis = 400,
            )
        }
        compose.waitForIdle()
        val dragged = checkNotNull(selected.get())
        assertNear(day.atTime(3, 0), dragged)
        assertNotEquals(tapped, dragged)
        assertNotEquals(day.atStartOfDay(), dragged)
    }
    private fun assertNear(expected: LocalDateTime, actual: LocalDateTime) {
        // Allow touch-coordinate quantization, not a different recording hour.
        assertTrue(
            "Expected $expected within 3 minutes, got $actual",
            Duration.between(expected, actual).abs() <= Duration.ofMinutes(3),
        )
    }

    @Test fun zoomChangesTheTimeAddressedAtTheSameScreenLocation() {
        display()
        compose.onNodeWithText("Zoom +").performClick()
        compose.onNodeWithContentDescription("Recording timeline").performTouchInput { click(Offset(width * .75f, height * .5f)) }
        compose.waitForIdle()
        val target = checkNotNull(selected.get())
        assertNear(day.atTime(13, 30), target)
    }
}
