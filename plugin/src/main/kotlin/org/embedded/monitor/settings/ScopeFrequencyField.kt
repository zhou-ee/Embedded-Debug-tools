package org.embedded.monitor.settings

import com.intellij.openapi.ui.ComboBox
import java.awt.CardLayout
import java.awt.Component
import javax.swing.DefaultListCellRenderer
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

internal class ScopeFrequencyField : JPanel(CardLayout()) {
    private val rateModel = SpinnerNumberModel(100.0, 1.0, 5000.0, 10.0)
    private val spinner = JSpinner(rateModel).apply {
        editor = JSpinner.NumberEditor(this, "0.###").apply { textField.columns = 5 }
        accessibleContext.accessibleName = "示波采样率（Hz）"
    }
    private val presets = ComboBox(EmbeddedMonitorSettings.RTT_SCOPE_RATES_HZ.asReversed().toTypedArray()).apply {
        selectedItem = 100
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                val text = if (value != null) "$value Hz" else ""
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }
        toolTipText = "RTT 固件采样率（Hz）"
        accessibleContext.accessibleName = "RTT 示波采样率（Hz）"
    }
    private var source = "swd"
    private var updating = false

    init {
        isOpaque = false
        add(spinner, "numeric")
        add(presets, "rtt")
    }

    val rateHz: Double
        get() {
            val value = if (source == "rtt") presets.selectedItem as Int else rateModel.number
            return EmbeddedMonitorSettings.scopeFrequencyForSource(value.toDouble(), source)
        }

    fun showRate(source: String, rateHz: Double) {
        val rate = EmbeddedMonitorSettings.scopeFrequencyForSource(rateHz, source)
        updating = true
        try {
            if (source == "rtt") {
                val preset = rate.toInt()
                if (presets.selectedItem != preset) presets.selectedItem = preset
            } else {
                rateModel.maximum = EmbeddedMonitorSettings.scopeFrequencyLimit(source)
                rateModel.stepSize = if (source == "uart") 1.0 else 10.0
                rateModel.value = rate
                spinner.toolTipText = if (source == "uart") "UART 固件采样率（1–1000 Hz）"
                    else "SWD 主机轮询频率（1–5000 Hz）"
            }
            if (this.source != source) {
                this.source = source
                (layout as CardLayout).show(this, if (source == "rtt") "rtt" else "numeric")
            }
        } finally {
            updating = false
        }
    }

    fun addRateChangeListener(onChange: (Double) -> Unit) {
        spinner.addChangeListener { if (!updating) onChange(rateHz) }
        presets.addActionListener { if (!updating) onChange(rateHz) }
    }
}
