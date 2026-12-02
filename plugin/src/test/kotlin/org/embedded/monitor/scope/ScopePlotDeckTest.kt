package org.embedded.monitor.scope

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeWaveformPanel
import org.embedded.monitor.core.ScopeXAxis
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

class ScopePlotDeckTest {
    @Test
    fun shiftDragUsesTheFrozenTimeViewportInEitherDirection() = SwingUtilities.invokeAndWait {
        val deck = ScopePlotDeck()
        val signal = ScopeVariable("signal", 0x20000000, 4)
        val samples = List(51) { index -> ScopeSample(index * 200_000_000L, index.toFloat()) }
        val selection = mutableListOf<ScopeMcpBounds>()
        try {
            deck.setFrame(mapOf(signal.channelId to samples), listOf(signal), null)
            deck.onTimeSelection = { selection.add(it) }
            deck.setTimePerDivision(0.4)
            val plot = deck.components.single() as ScopeWaveformPanel
            plot.setSize(640, 240)
            fun mouse(kind: Int, x: Int, button: Int) = plot.dispatchEvent(MouseEvent(plot, kind, 0,
                InputEvent.SHIFT_DOWN_MASK or InputEvent.BUTTON1_DOWN_MASK, x, 70, 1, false, button))
            mouse(MouseEvent.MOUSE_PRESSED, 510, MouseEvent.BUTTON1)
            deck.setFrame(mapOf(signal.channelId to (samples + ScopeSample(11_000_000_000L, 51f))), listOf(signal), null)
            mouse(MouseEvent.MOUSE_DRAGGED, 170, MouseEvent.NOBUTTON)
            mouse(MouseEvent.MOUSE_RELEASED, 170, MouseEvent.BUTTON1)
            val interval = selection.single()
            assertTrue(interval.fromNs in 6_000_000_000L..9_999_999_999L)
            assertTrue(interval.toNs in (interval.fromNs + 1)..10_000_000_000L)
            assertEquals(6.0 to 10.0, plot.timeRange())
        } finally {
            deck.stopRepaintTimer()
        }
    }

    @Test
    fun fftSnapshotUsesDisplayedTimeWindowAndOriginalTimestampsInVariableAxisMode() = SwingUtilities.invokeAndWait {
        val deck = ScopePlotDeck()
        val signal = ScopeVariable("signal", 0x20000000, 4)
        val x = ScopeVariable("position", 0x20000004, 4)
        val hidden = ScopeVariable("hidden", 0x20000008, 4, visible = false)
        val samples = List(50) { index -> ScopeSample(index * 200_000_000L, index.toFloat(), rawBits = index.toLong()) }
        try {
            deck.setFrame(mapOf(signal.channelId to samples, hidden.channelId to samples), listOf(signal, hidden), null)
            deck.setTimePerDivision(0.2)
            val snapshot = deck.spectrumSnapshot()
            assertTrue(snapshot.withinTimeWindow)
            assertEquals(samples.takeLast(11), snapshot.channels.single().samples)

            val sources = mutableMapOf(signal.channelId to samples, x.channelId to samples)
            val axis = ScopeXAxis.project(sources, x)
            deck.setFrame(sources, listOf(signal, x), axis)
            val variableAxis = deck.spectrumSnapshot()
            assertFalse(variableAxis.withinTimeWindow)
            assertEquals(samples.map { it.timestampNanos }, variableAxis.channels.single().samples.map { it.timestampNanos })
        } finally {
            deck.stopRepaintTimer()
        }
    }

    @Test
    fun splitChartsShareHostRangeAndPinWhileKeepingIndependentYAxes() = SwingUtilities.invokeAndWait {
        val deck = ScopePlotDeck()
        val a = ScopeVariable("rpm", 0x20000000, 4, displayLane = 1)
        val b = ScopeVariable("current", 0x20000004, 4, displayLane = 3)
        val frame = mapOf(a.channelId to listOf(ScopeSample(1_000_000_000L, 700f), ScopeSample(2_000_000_000L, 800f)),
            b.channelId to listOf(ScopeSample(10_000_000_000L, 0.4f), ScopeSample(11_000_000_000L, 0.5f)))
        try {
            deck.setFrame(frame, listOf(a, b), null)
            deck.setSplitDisplay(true)
            val rows = (deck.components.single() as JScrollPane).viewport.view as Container
            val plots = rows.components.map { row -> (row as Container).components.filterIsInstance<ScopeWaveformPanel>().single() }
            val (top, bottom) = plots
            assertEquals(11.0, top.latestTimeSec(), 0.0)
            assertEquals(top.timeRange(), bottom.timeRange())
            assertEquals(800f, top.referenceSeries()?.last()?.value)
            assertEquals(0.5f, bottom.referenceSeries()?.last()?.value)

            deck.setYRange(0.0, 1000.0, 1)
            deck.setYRange(-1.0, 1.0, 3)
            assertEquals(0.0 to 1000.0, top.yRange())
            assertEquals(-1.0 to 1.0, bottom.yRange())
            assertFalse(top.isAutoRange())
            assertFalse(bottom.isAutoRange())
            deck.setTimePerDivision(0.25)
            assertEquals(top.timeRange(), bottom.timeRange())

            bottom.setSize(640, 200)
            bottom.dispatchEvent(MouseEvent(bottom, MouseEvent.MOUSE_CLICKED, 0, InputEvent.ALT_DOWN_MASK,
                300, 80, 1, false, MouseEvent.BUTTON1))
            assertNotNull(bottom.horizontalView().pinned)
            assertEquals(bottom.horizontalView().pinned, top.horizontalView().pinned)

            deck.setSplitDisplay(false)
            val overlay = deck.components.single() as ScopeWaveformPanel
            assertEquals(bottom.timeRange(), overlay.timeRange())
            assertEquals(bottom.horizontalView().pinned, overlay.horizontalView().pinned)
            deck.setSplitDisplay(true)
            assertEquals(0.0 to 1000.0, top.yRange())
            assertEquals(-1.0 to 1.0, bottom.yRange())
        } finally {
            deck.stopRepaintTimer()
        }
    }
}
