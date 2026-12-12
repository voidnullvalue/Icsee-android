package com.voidnullvalue.icseelocal.recordings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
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
        assertTrue(tapped.hour in 17..18)
        selected.set(null)
        timeline.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        val dragged = checkNotNull(selected.get())
        assertTrue(dragged.hour in 1..5)
        assertNotEquals(tapped, dragged)
        assertNotEquals(day.atStartOfDay(), dragged)
    }
    @Test fun zoomChangesTheTimeAddressedAtTheSameScreenLocation() {
        display()
        compose.onNodeWithText("Zoom +").performClick()
        compose.onNodeWithContentDescription("Recording timeline").performTouchInput { click(Offset(width * .75f, height * .5f)) }
        compose.waitForIdle()
        val target = checkNotNull(selected.get())
        assertEquals(13, target.hour)
        assertTrue(target.minute in 29..30)
    }
}
