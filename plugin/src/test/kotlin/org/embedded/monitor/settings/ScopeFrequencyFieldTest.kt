package org.embedded.monitor.settings

import javax.swing.JComboBox
import javax.swing.JSpinner
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeFrequencyFieldTest {
    @Test
    fun rttOffersPresetRatesAndOtherSourcesUseNumericInput() = SwingUtilities.invokeAndWait {
        val field = ScopeFrequencyField()
        val presets = field.components.filterIsInstance<JComboBox<*>>().single()
        val spinner = field.components.filterIsInstance<JSpinner>().single()
        val changes = mutableListOf<Double>()
        field.addRateChangeListener { changes.add(it) }

        field.showRate("rtt", 800.0)
        assertTrue(presets.isVisible)
        assertFalse(presets.isEditable)
        assertEquals(listOf(1000, 500, 200, 100), (0 until presets.itemCount).map(presets::getItemAt))
        assertEquals(1000.0, field.rateHz, 0.0)
        assertTrue(changes.isEmpty())

        presets.selectedItem = 500
        assertEquals(listOf(500.0), changes)
        field.showRate("rtt", 750.0)
        assertEquals(500.0, field.rateHz, 0.0)

        field.showRate("uart", 800.0)
        assertTrue(spinner.isVisible)
        assertFalse(presets.isVisible)
        assertEquals(800.0, field.rateHz, 0.0)
        field.showRate("swd", 5000.0)
        assertEquals(5000.0, field.rateHz, 0.0)
        assertEquals(listOf(500.0), changes)
    }
}
