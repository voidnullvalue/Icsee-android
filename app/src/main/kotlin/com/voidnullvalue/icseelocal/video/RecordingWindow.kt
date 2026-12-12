package com.voidnullvalue.icseelocal.video

/** Validated trim offsets relative to the selected file, not the requested window. */
internal data class RecordingWindow(val durationUs: Long, val startUs: Long, val endUs: Long)

internal fun recordingWindow(fileBegin: String, fileEnd: String, trimBegin: String?, trimEnd: String?): RecordingWindow {
    val begin = fileBegin.trim()
    val end = fileEnd.trim()
    val start = trimBegin?.trim() ?: begin
    val stop = trimEnd?.trim() ?: end
    require(start >= begin && stop <= end && start < stop) { "Recording window is outside the selected file" }
    val duration = requireNotNull(RecordedClipExporter.clipDurationUs(begin, end)) { "Invalid recording duration" }
    val startUs = if (start == begin) 0L else requireNotNull(RecordedClipExporter.clipDurationUs(begin, start))
    val endUs = if (stop == end) duration else requireNotNull(RecordedClipExporter.clipDurationUs(begin, stop))
    return RecordingWindow(duration, startUs, endUs)
}

internal enum class TransferOutcome { TERMINATED, BUDGET, INTERRUPTED }

/** A bounded thumbnail is intentionally partial; an export never is. */
internal fun transferAccepted(outcome: TransferOutcome, bytes: Long, prefix: Boolean): Boolean =
    bytes > 0 && (prefix || outcome == TransferOutcome.TERMINATED)
