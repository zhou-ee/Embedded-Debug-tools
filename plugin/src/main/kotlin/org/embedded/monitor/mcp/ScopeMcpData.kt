package org.embedded.monitor.mcp

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ScopeSamples
import org.embedded.monitor.core.ScopeTimelineEvent
import org.embedded.monitor.core.ValueFormat
import java.util.UUID

internal data class ScopeMcpChannel(
    val id: String,
    val name: String,
    val format: ValueFormat,
    val xAxis: Boolean,
    val resolved: Boolean,
    val oldestNs: Long?,
    val latestNs: Long?,
    val samples: List<ScopeSample>,
    val evictedThroughNs: Long? = null,
)

internal data class ScopeMcpBounds(val fromNs: Long, val toNs: Long)

internal data class ScopeSelection(val streamId: String, val bounds: ScopeMcpBounds)

internal data class ScopeSelectionState(val streamId: String, val retained: ScopeMcpBounds?, val selection: ScopeSelection?)

internal data class ScopeMcpFrame(
    val id: String,
    val state: String,
    val paused: Boolean,
    val selectedSource: String,
    val configuredRateHz: Double,
    val missingChannelSamples: Long,
    val transportLostSamples: Long,
    val targetDroppedFrames: Long?,
    val channels: List<ScopeMcpChannel>,
    val captureBounds: ScopeMcpBounds? = null,
    val epochStartNs: Long? = null,
    val nominalPeriodNs: Long? = null,
    val transportSequenceObserved: Boolean = false,
    val quality: ScopeMcpQuality? = null,
    val crossing: ScopeMcpCrossing? = null,
    val incident: ScopeMcpIncident? = null,
    val debugPause: ScopeMcpDebugPause? = null,
    val sourceStreamId: String? = null,
    val context: ScopeMcpContext? = null,
    val triggerRequest: ScopeMcpTriggerRequest? = null,
    val timeline: List<ScopeTimelineEvent>? = null,
    val selection: ScopeSelection? = null,
) {
    fun status() = ScopeMcpStatus(
        id, state, paused, selectedSource, configuredRateHz,
        missingChannelSamples, transportLostSamples, targetDroppedFrames,
        channels.map { ScopeMcpChannelInfo(it.id, it.name, it.format, it.xAxis, it.resolved, it.oldestNs, it.latestNs) },
        captureBounds,
        quality = quality,
        crossing = crossing,
        incident = incident,
        debugPause = debugPause,
        sourceStreamId = sourceStreamId,
        context = context,
        triggerRequest = triggerRequest,
        timeline = timeline,
        selection = selection,
    )
}

internal data class ScopeMcpStatus(
    val streamId: String,
    val targetState: String,
    val scopePaused: Boolean,
    val selectedSource: String,
    val configuredRateHz: Double,
    val missingChannelSamples: Long,
    val transportLostSamples: Long,
    val targetDroppedFrames: Long?,
    val channels: List<ScopeMcpChannelInfo>,
    val captureBounds: ScopeMcpBounds?,
    val summary: List<ScopeMcpReadChannel>? = null,
    val csv: ScopeMcpCsvExport? = null,
    val quality: ScopeMcpQuality? = null,
    val recordings: List<ScopeMcpRecordingOverview>? = null,
    val crossing: ScopeMcpCrossing? = null,
    val incident: ScopeMcpIncident? = null,
    val debugPause: ScopeMcpDebugPause? = null,
    val sourceStreamId: String? = null,
    val context: ScopeMcpContext? = null,
    val debuggerCapabilities: Map<String, Boolean>? = null,
    val pluginVersion: String? = null,
    val triggerRequest: ScopeMcpTriggerRequest? = null,
    val timeline: List<ScopeTimelineEvent>? = null,
    val selection: ScopeSelection? = null,
)

internal data class ScopeMcpChannelInfo(
    val id: String,
    val name: String,
    val format: ValueFormat,
    val xAxis: Boolean,
    val resolved: Boolean,
    val oldestNs: Long?,
    val latestNs: Long?,
)

internal data class ScopeMcpRange(val fromNs: Long?, val toNs: Long?, val afterNs: Long? = null) {
    init {
        require(fromNs == null || afterNs == null) { "Use either fromNs or afterNs." }
        require(listOfNotNull(fromNs, toNs, afterNs).all { it >= 0 }) { "Timestamps must be non-negative." }
        val lower = fromNs ?: afterNs
        require(lower == null || toNs == null || lower <= toNs) { "Start timestamp must be <= toNs." }
    }

    fun select(samples: List<ScopeSample>, from: Long, to: Long): List<ScopeSample> {
        val start = ScopeSamples.firstAtOrAfter(samples, from)
        val end = lastIndexExclusive(samples, to)
        return samples.subList(start, maxOf(start, end))
    }

    private fun lastIndexExclusive(samples: List<ScopeSample>, timestamp: Long): Int {
        val index = ScopeSamples.firstAtOrAfter(samples, timestamp)
        return if (samples.getOrNull(index)?.timestampNanos == timestamp) index + 1 else index
    }
}

internal object ScopeMcpData {
    const val MAX_CHANNELS = 8
    const val MAX_RAW_POINTS_PER_CHANNEL = 128
    const val MAX_CAPTURE_POINTS_PER_CHANNEL = 32_000
    const val MAX_CAPTURE_SECONDS = 30
    private const val RECENT_NS = 2_000_000_000L

    fun selectedRange(frame: ScopeMcpFrame, ids: List<String>, selection: ScopeSelection? = frame.selection, afterNs: Long? = null): ScopeMcpRange {
        val current = requireNotNull(selection) { "Select a time range in the oscilloscope first." }
        requireRetainedRange(frame, selectChannels(frame, ids), current)
        val (from, to) = current.bounds
        require(afterNs == null || afterNs in 0 until to) { "afterNs must precede the end of the selected range." }
        return ScopeMcpRange(if (afterNs == null) from else maxOf(from, afterNs + 1), to)
    }

    internal fun requireRetainedRange(frame: ScopeMcpFrame, channels: List<ScopeMcpChannel>, selection: ScopeSelection) {
        require(frame.id == selection.streamId && frame.captureBounds == null) { "The selected range belongs to a different waveform stream." }
        val (from, to) = selection.bounds
        require(channels.isNotEmpty() && channels.all { channel ->
            channel.oldestNs?.let { it <= from } == true && channel.latestNs?.let { it >= to } == true
        }) { "The selected range is no longer fully retained for these channels. Make a new selection." }
    }

    fun capture(frame: ScopeMcpFrame, ids: List<String>, range: ScopeMcpRange): ScopeMcpFrame {
        val end = range.toNs ?: selectChannels(frame, ids).map { it.latestNs }.let { ends ->
            require(ends.none { it == null }) { "Some selected channels have no retained samples." }
            ends.filterNotNull().minOrNull()
        }
        val window = window(frame, ids, range.copy(toNs = end))
        require(window.endReached != false) {
            "The selected channels have not reached toNs. Use durationSeconds to capture future samples."
        }
        require(window.channels.any { it.samples.isNotEmpty() }) { "No retained samples in that time range." }
        require(!window.retentionClipped) { "Some of the requested data is no longer retained. Use the bounds from embedded_scope_status." }
        val quality = ScopeMcpQualityAccumulator(window.channels).apply { append(window.channels) }.report()
        return freezeCapture(frame, window.channels, ScopeMcpBounds(checkNotNull(window.fromNs), checkNotNull(window.toNs)))
            .copy(quality = quality)
    }

    fun freezeCapture(frame: ScopeMcpFrame, channels: List<ScopeMcpChannel>, bounds: ScopeMcpBounds): ScopeMcpFrame {
        channels.forEach { checkCaptureSize(it.samples.size) }
        return frame.copy(
            id = "capture-${UUID.randomUUID()}",
            channels = channels.map { channel ->
                val samples = channel.samples.toList()
                channel.copy(oldestNs = samples.firstOrNull()?.timestampNanos,
                    latestNs = samples.lastOrNull()?.timestampNanos, samples = samples, evictedThroughNs = null)
            },
            captureBounds = bounds,
            debugPause = null,
            sourceStreamId = frame.sourceStreamId ?: frame.id,
            timeline = frame.timeline?.filter { event -> event.anchorNs?.let { it in bounds.fromNs..bounds.toNs } == true },
            selection = null,
        )
    }

    fun checkCaptureSize(points: Int) {
        require(points <= MAX_CAPTURE_POINTS_PER_CHANNEL) {
            "A capture supports up to $MAX_CAPTURE_POINTS_PER_CHANNEL points per channel. Choose a shorter interval."
        }
    }

    fun read(
        frame: ScopeMcpFrame, ids: List<String>, range: ScopeMcpRange, rawLimit: Int?,
        includeStatistics: Boolean = false, previewBuckets: Int? = null, lagMaxSamples: Int? = null,
    ): ScopeMcpRead {
        require(rawLimit == null || rawLimit in 1..MAX_RAW_POINTS_PER_CHANNEL) {
            "rawLimit must be between 1 and $MAX_RAW_POINTS_PER_CHANNEL."
        }
        require(previewBuckets == null || previewBuckets in 1..64) { "previewBuckets must be between 1 and 64." }
        require(lagMaxSamples == null || (lagMaxSamples in 1..128 && ids.size == 2)) {
            "lagMaxSamples must be between 1 and 128 and requires exactly two ordered channel IDs."
        }
        val window = window(frame, ids, range)
        val previewBounds = if (window.fromNs != null && window.toNs != null && window.fromNs <= window.toNs)
            ScopeMcpBounds(window.fromNs, window.toNs) else null
        // Use one timestamp for pagination across channels, including channels with uneven sample counts.
        val pageEnd = rawLimit?.let { limit ->
            window.channels.filter { it.samples.size > limit }.minOfOrNull { it.samples[limit - 1].timestampNanos }
        }
        val channels = window.channels.map { channel ->
            val page = pageEnd?.let { end -> channel.samples.takeWhile { it.timestampNanos <= end } } ?: channel.samples
            ScopeMcpReadChannel(channel.id, channel.name, channel.format, channel.xAxis, summarize(page, channel.format),
                if (rawLimit == null) null else page.map { point(it, channel.format) },
                if (includeStatistics) ScopeMcpAnalysis.statistics(channel) else null,
                previewBuckets?.let { buckets ->
                    previewBounds?.let { ScopeMcpAnalysis.preview(channel, it, buckets, frame.nominalPeriodNs) }.orEmpty()
                })
        }
        val lastSampleNs = channels.mapNotNull { it.summary.lastNs }.maxOrNull()
        // An empty poll keeps its cursor. A complete page advances only through the last sample served.
        return ScopeMcpRead(frame.id, window.fromNs, window.toNs, pageEnd ?: lastSampleNs ?: range.afterNs,
            pageEnd != null, window.retentionClipped, window.endReached, channels,
            lagMaxSamples?.let { ScopeMcpAnalysis.lag(window.channels[0], window.channels[1], it) })
    }

    fun validateChannels(ids: List<String>) {
        require(ids.size in 1..MAX_CHANNELS && ids.distinct().size == ids.size) {
            "Provide 1 to $MAX_CHANNELS distinct channel IDs from embedded_scope_status or the capture."
        }
    }

    private data class Window(
        val fromNs: Long?,
        val toNs: Long?,
        val channels: List<ScopeMcpChannel>,
        val retentionClipped: Boolean,
        val endReached: Boolean?,
    )

    fun selectChannels(frame: ScopeMcpFrame, ids: List<String>): List<ScopeMcpChannel> {
        validateChannels(ids)
        return ids.map { id ->
            frame.channels.firstOrNull { it.id == id && it.resolved }
                ?: throw IllegalArgumentException("Unknown or unresolved scope channel: $id")
        }
    }

    private fun window(frame: ScopeMcpFrame, ids: List<String>, range: ScopeMcpRange): Window {
        val channels = selectChannels(frame, ids)
        val oldest = channels.mapNotNull { it.oldestNs }.minOrNull()
        val latest = channels.mapNotNull { it.latestNs }.maxOrNull()
        val bounds = frame.captureBounds
        val to = range.toNs ?: bounds?.toNs ?: latest
        val requestedFrom = range.fromNs ?: range.afterNs?.let { if (it == Long.MAX_VALUE) it else it + 1 }
        val from = requestedFrom ?: bounds?.fromNs ?: to?.let { (it - RECENT_NS).coerceAtLeast(oldest ?: 0) }
        val sliced = channels.map { channel ->
            val samples = if (from == null || to == null || from > to || range.afterNs == Long.MAX_VALUE) emptyList()
                else range.select(channel.samples, from, to)
            channel.copy(samples = samples)
        }
        // A capture covers its requested interval, even if no point lies on a boundary.
        // Live history begins with this epoch and excludes samples evicted by the ring.
        val clipped = if (bounds != null) {
            (requestedFrom != null && requestedFrom < bounds.fromNs) || (range.toNs != null && range.toNs < bounds.fromNs)
        } else {
            from != null && (frame.epochStartNs?.let { from < it } == true ||
                channels.any { channel -> channel.evictedThroughNs?.let { it >= from } == true })
        }
        val endReached = range.toNs?.let { end ->
            if (bounds != null) end <= bounds.toNs else channels.all { channel -> channel.latestNs?.let { it >= end } == true }
        }
        return Window(from, to, sliced, clipped, endReached)
    }

    private fun summarize(samples: List<ScopeSample>, format: ValueFormat): ScopeMcpSummary {
        var min: ScopeSample? = null
        var max: ScopeSample? = null
        var missing = 0
        var nonFinite = 0
        var gaps = 0
        for (sample in samples) {
            if (sample.gapBefore) gaps++
            val bits = sample.rawBits
            if (bits == null) {
                missing++
                continue
            }
            if (format == ValueFormat.F32 && !Float.fromBits(bits.toInt()).isFinite() ||
                format == ValueFormat.F64 && !Double.fromBits(bits).isFinite()
            ) {
                nonFinite++
                continue
            }
            if (min == null || compare(bits, checkNotNull(min.rawBits), format) < 0) min = sample
            if (max == null || compare(bits, checkNotNull(max.rawBits), format) > 0) max = sample
        }
        return ScopeMcpSummary(samples.size, missing, nonFinite, gaps, samples.firstOrNull()?.timestampNanos,
            samples.lastOrNull()?.timestampNanos, min?.let { point(it, format) }, max?.let { point(it, format) })
    }

    internal fun compare(a: Long, b: Long, format: ValueFormat): Int = when (format) {
        ValueFormat.I8 -> a.toByte().compareTo(b.toByte())
        ValueFormat.I16 -> a.toShort().compareTo(b.toShort())
        ValueFormat.I32 -> a.toInt().compareTo(b.toInt())
        ValueFormat.I64 -> a.compareTo(b)
        ValueFormat.U8, ValueFormat.U16, ValueFormat.U32, ValueFormat.U64 -> a.toULong().compareTo(b.toULong())
        ValueFormat.F32 -> Float.fromBits(a.toInt()).compareTo(Float.fromBits(b.toInt()))
        ValueFormat.F64 -> Double.fromBits(a).compareTo(Double.fromBits(b))
    }

    internal fun point(sample: ScopeSample, format: ValueFormat) = ScopeMcpPoint(
        sample.timestampNanos, sample.rawBits?.let { value(it, format) }, sample.gapBefore,
        sample.unsignedWraps.takeIf { format.isUnsigned },
    )

    fun value(bits: Long, format: ValueFormat): Any? = when (format) {
        ValueFormat.I8 -> bits.toByte()
        ValueFormat.I16 -> bits.toShort()
        ValueFormat.I32 -> bits.toInt()
        ValueFormat.I64 -> bits.toString()
        ValueFormat.U8, ValueFormat.U16, ValueFormat.U32 -> bits
        ValueFormat.U64 -> bits.toULong().toString()
        ValueFormat.F32 -> Float.fromBits(bits.toInt()).takeIf(Float::isFinite)
        ValueFormat.F64 -> Double.fromBits(bits).takeIf(Double::isFinite)
    }
}

internal data class ScopeMcpRead(
    val viewId: String,
    val fromNs: Long?,
    val toNs: Long?,
    val nextAfterNs: Long?,
    val hasMore: Boolean,
    val retentionClipped: Boolean,
    val requestedEndReached: Boolean?,
    val channels: List<ScopeMcpReadChannel>,
    val lag: ScopeMcpLag? = null,
)

internal data class ScopeMcpReadChannel(
    val id: String,
    val name: String,
    val format: ValueFormat,
    val xAxis: Boolean,
    val summary: ScopeMcpSummary,
    val points: List<ScopeMcpPoint>?,
    val statistics: ScopeMcpStatistics? = null,
    val preview: List<ScopeMcpPoint>? = null,
)

internal data class ScopeMcpSummary(
    val points: Int,
    val missing: Int,
    val nonFinite: Int,
    val gapsBefore: Int,
    val firstNs: Long?,
    val lastNs: Long?,
    val min: ScopeMcpPoint?,
    val max: ScopeMcpPoint?,
)

internal data class ScopeMcpPoint(val timeNs: Long, val value: Any?, val gapBefore: Boolean, val unsignedWraps: Long?)

internal data class WatchMcpFrame(
    val targetState: String,
    val bindingsReady: Boolean,
    val cachedValues: List<WatchMcpValue>,
    val nextOffset: Int?,
)

internal data class WatchMcpValue(
    val id: String,
    val expression: String,
    val typeName: String,
    val autoRefresh: Boolean,
    val value: Any?,
)
