package org.embedded.monitor.scope

import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.embedded.monitor.mcp.ScopeMcpData
import org.embedded.monitor.mcp.ScopeMcpFrame
import org.embedded.monitor.mcp.ScopeMcpRange
import org.embedded.monitor.mcp.ScopeSelection

/** Desktop CSV exports use the available ring history without imposing MCP response limits. */
internal fun rangeExportChannels(
    frame: ScopeMcpFrame,
    requested: ScopeSelection,
    clipToRetained: Boolean,
): List<ScopeMcpChannel> {
    val channels = frame.channels.filter { it.resolved && it.oldestNs != null && it.latestNs != null }
    require(channels.isNotEmpty()) { "可见通道暂无采样数据。" }
    val (from, to) = requested.bounds
    val bounds = if (clipToRetained) {
        ScopeMcpBounds(maxOf(from, channels.maxOf { checkNotNull(it.oldestNs) }),
            minOf(to, channels.minOf { checkNotNull(it.latestNs) }))
    } else requested.bounds
    require(bounds.fromNs <= bounds.toNs) { "当前视窗内暂无共同保留的采样。" }
    ScopeMcpData.requireRetainedRange(frame, channels, requested.copy(bounds = bounds))
    val range = ScopeMcpRange(bounds.fromNs, bounds.toNs)
    return channels.map { it.copy(samples = range.select(it.samples, bounds.fromNs, bounds.toNs)) }
        .also { require(it.any { channel -> channel.samples.isNotEmpty() }) { "所选范围内暂无采样。" } }
}
