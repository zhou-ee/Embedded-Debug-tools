package org.embedded.monitor.registers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvdRegisterAccessTest {
    @Test
    fun parsesInheritedPermissionsAndSideEffectsFromDeviceClusterRegisterAndFields() {
        val xml = """
            <device><name>Test</name><size>16</size><access>read-write</access><peripherals>
              <peripheral><name>TIM</name><baseAddress>0x40000000</baseAddress><registers>
                <cluster><name>Group</name><addressOffset>0x20</addressOffset><access>read-only</access>
                  <register><name>A</name><addressOffset>0</addressOffset><readAction>clear</readAction></register>
                  <register derivedFrom="A"><name>B</name><addressOffset>2</addressOffset></register>
                </cluster>
                <register><name>C</name><addressOffset>0x40</addressOffset><fields>
                  <field><name>FLAG</name><bitRange>[0]</bitRange><modifiedWriteValues>oneToClear</modifiedWriteValues></field>
                  <field derivedFrom="FLAG"><name>OTHER</name><bitOffset>1</bitOffset><readAction>clear</readAction></field>
                </fields></register>
              </registers></peripheral>
              <peripheral derivedFrom="TIM"><name>TIM2</name><baseAddress>0x40001000</baseAddress></peripheral>
            </peripherals></device>
        """.trimIndent()
        val device = SvdParser.parse(xml.byteInputStream())
        val copy = device.peripherals.first { it.name == "TIM2" }
        val b = copy.registers.first { it.name == "B" }
        assertEquals("TIM2/Group/B", b.path)
        assertEquals(0x40001022L, b.address)
        assertEquals(2, b.size)
        assertEquals("read-only", b.access)
        assertTrue(b.hasReadEffect)
        assertNotNull(SvdRegisterWrite(b).problem)
        val c = copy.registers.first { it.name == "C" }
        assertEquals(listOf(0, 1), c.fields.map { it.bitOffset })
        assertEquals(SvdWriteAction.ONE_TO_CLEAR, c.fields[1].writeAction)
        assertTrue(c.hasReadEffect)
    }

    @Test
    fun bulkNeverCrossesSkippedAddressesAndExplicitReadDoesNotReadNeighbors() {
        fun reg(name: String, offset: Long, access: String? = null, readAction: String? = null) =
            SvdRegister(name, address = 0x40000000 + offset, access = access, path = "TEST/$name", readAction = readAction)
        val a = reg("A", 0)
        val b = reg("B", 4)
        val readClear = reg("STATUS", 8, readAction = "clear")
        val alias = reg("ALIAS", 8)
        val writeOnly = reg("COMMAND", 12, access = "write-only")
        val c = reg("C", 16)
        val d = reg("D", 24)
        val registers = listOf(a, b, readClear, alias, writeOnly, c, d)
        val policy = SvdRegisterReadPolicy(registers)
        assertFalse(policy.mayPoll(alias))
        assertEquals(listOf(listOf(a, b), listOf(c), listOf(d)), policy.plan(registers).map { it.registers })
        assertEquals(1, policy.plan(listOf(readClear), explicit = true).single().count)
        assertTrue(policy.plan(listOf(writeOnly), explicit = true).isEmpty())
        assertTrue(policy.plan(listOf(a, b), explicit = true).isEmpty())
    }

    @Test
    fun fieldWriteNeutralizesNeighborEffectsAndKeepsOrdinaryBits() {
        val clear = SvdField("FLAG", bitOffset = 0, bitWidth = 1, writeAction = SvdWriteAction.ONE_TO_CLEAR)
        val lowClear = SvdField("LOW", bitOffset = 1, bitWidth = 1, writeAction = SvdWriteAction.ZERO_TO_CLEAR)
        val readOnly = SvdField("RO", bitOffset = 2, bitWidth = 1, access = "read-only")
        val reg = SvdRegister("MIX", address = 0x40000000, size = 1, path = "TEST/MIX",
            fields = listOf(clear, lowClear, readOnly))
        val write = SvdRegisterWrite(reg)
        assertNull(write.problem)
        assertEquals(0xFAUL, write.defaultWord(0xFFUL))
        assertEquals(0xFBUL, write.wordForField(clear, 1UL, 0xFFUL, canPoll = true))
        assertEquals(0xF8UL, write.wordForField(lowClear, 1UL, 0xFFUL, canPoll = true))
        assertEquals(0xFBUL, write.validateWord(0xFFUL))
        assertNotNull(write.fieldProblem(clear, canPoll = false))
        assertNotNull(write.fieldProblem(readOnly, canPoll = true))
        assertTrue(runCatching { write.validateWord(0x100UL) }.isFailure)
    }

    @Test
    fun verificationSkipsWriteActionsAndReadSideEffects() {
        val value = SvdField("VALUE", bitOffset = 4, bitWidth = 2)
        val clear = SvdField("FLAG", bitOffset = 0, bitWidth = 1, writeAction = SvdWriteAction.ONE_TO_CLEAR)
        val reg = SvdRegister("MIX", address = 0x40000000, path = "TEST/MIX", fields = listOf(value, clear))
        val write = SvdRegisterWrite(reg)
        assertEquals(0x30UL, write.verificationMask(null, true))
        assertEquals(0x30UL, write.verificationMask(value, true))
        assertEquals(0UL, write.verificationMask(clear, true))
        assertEquals(0UL, write.verificationMask(value, false))
        assertEquals(0UL, write.verificationMask(null,
            SvdRegisterReadPolicy(listOf(reg.copy(readAction = "clear"))).mayPoll(reg)))
    }

    @Test
    fun rejectsWriteOutsideConstraintAndUnresolvedRegisterInheritance() {
        val reg = SvdRegister("LIMIT", address = 0x40000000, path = "TEST/LIMIT",
            writeConstraint = SvdWriteConstraint(minimum = 1UL, maximum = 5UL))
        val write = SvdRegisterWrite(reg)
        assertEquals(5UL, write.validateWord(5UL))
        assertTrue(runCatching { write.validateWord(6UL) }.isFailure)
        val unresolved = reg.copy(unresolvedInheritance = true)
        assertFalse(unresolved.canRead)
        assertNotNull(SvdRegisterWrite(unresolved).problem)
    }
}
