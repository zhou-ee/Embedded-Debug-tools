package org.embedded.monitor.scope

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import javax.swing.AbstractButton
import javax.swing.Icon

internal fun <T : AbstractButton> T.withScopeIcon(icon: Icon, name: String, tooltip: String = name): T = apply {
    this.icon = icon
    toolTipText = tooltip
    getAccessibleContext().accessibleName = name
    preferredSize = Dimension(JBUI.scale(26), JBUI.scale(26))
    margin = JBUI.insets(0)
}

internal object ScopeSpectrumIcon : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)

    override fun paintIcon(component: Component?, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create() as Graphics2D
        try {
            g.translate(x, y)
            val scale = iconWidth / 16.0
            g.scale(scale, scale)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = if (component?.isEnabled == false) UIUtil.getLabelDisabledForeground() else JBColor.foreground()
            g.stroke = BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(Path2D.Double().apply {
                moveTo(1.5, 3.0)
                lineTo(1.5, 13.5)
                lineTo(14.5, 13.5)
                moveTo(4.5, 12.0)
                lineTo(4.5, 7.5)
                moveTo(7.5, 12.0)
                lineTo(7.5, 2.5)
                moveTo(10.5, 12.0)
                lineTo(10.5, 9.5)
                moveTo(13.5, 12.0)
                lineTo(13.5, 5.5)
            })
        } finally {
            g.dispose()
        }
    }
}
