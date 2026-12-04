package org.embedded.monitor.settings

import com.intellij.util.xmlb.XmlSerializer
import org.embedded.monitor.agent.ScopeTargetResolver
import org.jdom.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopePreferencesTest {
    @Test
    fun rttReadLimitDefaultsTo128AndSurvivesWorkspaceSerialization() {
        val oldXml = Element("State").addContent(
            Element("option").setAttribute("name", "scopeSource").setAttribute("value", "rtt"),
        )
        val old = XmlSerializer.deserialize(oldXml, EmbeddedMonitorSettings.State::class.java)
        val settings = EmbeddedMonitorSettings()
        settings.loadState(old)
        assertEquals(128, settings.rttReadLimitBytes)
        settings.update { it.rttReadLimitBytes = 192 }
        settings.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(settings.state), EmbeddedMonitorSettings.State::class.java))
        assertEquals(192, settings.rttReadLimitBytes)
        settings.loadState(settings.state.copy(rttReadLimitBytes = 129))
        assertEquals(128, settings.rttReadLimitBytes)
    }

    @Test
    fun independentRatesInheritLegacyValueAndSurviveWorkspaceSerialization() {
        val settings = EmbeddedMonitorSettings()
        settings.loadState(EmbeddedMonitorSettings.State(scopeFreqHz = 800.0))
        assertEquals(800.0, settings.scopeFrequency("swd"), 0.0)
        assertEquals(1000.0, settings.scopeFrequency("rtt"), 0.0)
        assertEquals(800.0, settings.scopeFrequency("uart"), 0.0)

        settings.setScopeFrequency("rtt", 500.0)
        settings.setScopeFrequency("uart", 250.0)
        settings.setScopeFrequency("swd", 2500.0)
        settings.setScopeSource("rtt")

        val restored = EmbeddedMonitorSettings()
        restored.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(settings.state), EmbeddedMonitorSettings.State::class.java))
        assertEquals(500.0, restored.scopeFrequency(), 0.0)
        assertEquals(250.0, restored.scopeFrequency("uart"), 0.0)
        assertEquals(2500.0, restored.scopeFrequency("swd"), 0.0)
    }

    @Test
    fun axisPreferenceFollowsTheSelectedDeclarationEvenWhenAddressesAreReused() {
        val a = PersistedScopeChannel(name = "ticks", address = 0x20001000, expression = "ticks", declarationFile = "a.c")
        val b = a.copy(declarationFile = "b.c", useAsXAxis = true)
        val serialized = XmlSerializer.serialize(EmbeddedMonitorSettings.State(scopeChannels = mutableListOf(a, b)))
        val restored = XmlSerializer.deserialize(serialized, EmbeddedMonitorSettings.State::class.java)
        var sequence = 0L
        val (channels, axis) = ScopeTargetResolver.restoreChannels(restored.scopeChannels) { ++sequence }
        assertEquals(2, channels.size)
        assertEquals("b.c", channels.single { it.channelId == axis }.declarationFile)
        assertTrue(channels.none { it.resolved })
        assertNull(ScopeTargetResolver.restoreChannels(listOf(a)) { ++sequence }.second)
    }
}
