package com.sebialex.agent.obd.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ObdFormulaTest {

    private fun eval(formula: String, vararg bytes: Int): Double = ObdFormula.compile(formula)(bytes.map { it.toDouble() }.toDoubleArray())

    @Test
    fun `standard pid formulas evaluate correctly`() {
        // Engine rpm 010C: (A*256+B)/4, raw 1A F8 -> (26*256+248)/4 = 1726 rpm
        assertEquals(1726.0, eval("(A*256+B)/4", 0x1A, 0xF8), 1e-9)
        // Coolant 0105: A-40, raw 54 -> 44 °C
        assertEquals(44.0, eval("A-40", 0x54), 1e-9)
        // MAP 010B: A*0.079, raw 0x3E (62) -> 4.898 kPa? no: 62*0.079 = 4.898; typical idle raw ~60 -> 4.74
        assertEquals(62 * 0.079, eval("A*0.079", 62), 1e-9)
        // Fuel trim 0106: (A-128)*0.78125, raw 0x83 (131) -> 2.34375 %
        assertEquals((131 - 128) * 0.78125, eval("(A-128)*0.78125", 131), 1e-9)
        // Throttle 0111: A*0.392157, raw 0x1E (30) -> 11.76 %
        assertEquals(30 * 0.392157, eval("A*0.392157", 30), 1e-9)
        // Timing advance 010E: A/2-64, raw 0x54 (84) -> -22
        assertEquals(-22.0, eval("A/2-64", 84), 1e-9)
    }

    @Test
    fun `parentheses and unary minus work`() {
        assertEquals(9.0, eval("(1+2)*(2+1)"), 1e-9)
        assertEquals(-4.0, eval("A-2*4", 4), 1e-9)
        assertEquals(-8.0, eval("-A*2", 4), 1e-9)
    }

    @Test
    fun `missing bytes read as zero`() {
        assertEquals(10.0, eval("A+B", 10), 1e-9)
    }

    @Test
    fun `rejects malformed formulas`() {
        assertThrows(IllegalArgumentException::class.java) { ObdFormula.compile("A*0.25-40; DROP TABLE") }
        assertThrows(IllegalArgumentException::class.java) { ObdFormula.compile("A*") }
        assertThrows(IllegalArgumentException::class.java) { ObdFormula.compile("(A") }
        assertThrows(IllegalArgumentException::class.java) { ObdFormula.compile("") }
    }
}
