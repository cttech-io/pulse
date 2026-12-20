package com.kei.pulse.root

import com.kei.pulse.model.DeviceProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SuRootTest {

    @Test
    fun `decode keeps the whole stdout like PServer`() {
        assertEquals("cpu 1 2\ncpu0 3 4", SuRoot.decode("cpu 1 2\ncpu0 3 4\n"))
        assertEquals("3187200", SuRoot.decode("  3187200 \n"))
    }

    @Test
    fun `decode treats blank and null as no value`() {
        assertNull(SuRoot.decode(""))
        assertNull(SuRoot.decode("\n \n"))
        assertNull(SuRoot.decode("null"))
    }

    @Test
    fun `session line isolates the command and ends with its marker`() {
        val line = SuRoot.sessionLine("cat /proc/stat", 7)
        assertTrue(line.startsWith("( cat /proc/stat\n)"))
        assertTrue(line.contains("</dev/null 2>/dev/null"))
        assertTrue(line.endsWith("echo '${SuRoot.endMarker(7)}'\n"))
    }

    @Test
    fun `custom ROM SM8550 resolves to the SD 8 Gen 2 profile`() {
        assertSame(DeviceProfiles.SD8GEN2, DeviceProfiles.forSoc("SM8550"))
        assertSame(DeviceProfiles.SD8GEN2, DeviceProfiles.forSoc("QCS8550"))
    }
}
