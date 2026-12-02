package org.embedded.monitor.core

import org.embedded.monitor.agent.CortexFault

internal enum class ScopeEventKind(val label: String) {
    PAUSE("暂停"), RESUME("恢复"), BREAKPOINT("断点"), WATCHPOINT("数据观察点"),
    FAULT("故障现场"), GAP("采样空档"), MISSING("缺样"), TRANSPORT_LOSS("传输丢样"),
}

internal enum class ScopeEventClock(val label: String) {
    HOST_OBSERVED("主机观察 · 以最近收到的采样定位"),
    SAMPLE_TIMELINE("采样时间线 · 空档或缺样边界"),
}

internal data class ScopeTimelineEvent(
    val id: Long,
    val streamId: String,
    val kind: ScopeEventKind,
    val clock: ScopeEventClock,
    val observedAtEpochMs: Long,
    val anchorNs: Long?,
    val detail: String,
    val previousSampleNs: Long? = null,
    val pauseId: String? = null,
    val fault: CortexFault? = null,
)

internal const val SCOPE_TIMELINE_CAPACITY = 256
