package com.kei.pulse.model

import com.kei.pulse.data.FanController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Runs the real shell commands against a fake sysfs tree. */
class KernelFanTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sh(command: String): String {
        val p = ProcessBuilder("sh", "-c", "( $command\n) 2>/dev/null").start()
        return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    }

    private fun handBack(vararg zones: Pair<String, String>): String {
        val root = tmp.newFolder()
        zones.forEachIndexed { i, (type, temp) ->
            File(root, "thermal_zone$i").apply { mkdirs() }.let {
                File(it, "type").writeText("$type\n")
                File(it, "temp").writeText("$temp\n")
            }
        }
        val pwm = File(root, "pwm1").apply { writeText("51\n") }
        val reply = sh(KernelFan.handBackCommand(pwm.path, root.path))
        assertEquals("the reply is what the fan now holds", pwm.readText().trim(), reply)
        return reply
    }

    @Test
    fun `hand-back follows the device tree's trips`() {
        assertEquals("0", handBack("cpu-1-9" to "42000", "gpuss-0" to "49900"))
        assertEquals("40", handBack("cpu-1-9" to "42000", "gpuss-0" to "50000"))
        assertEquals("65", handBack("cpu-1-9" to "55000"))
        assertEquals("100", handBack("cpu-1-10" to "70000", "gpuss-1" to "61000"))
        assertEquals("175", handBack("gpuss-0" to "85000"))
        assertEquals("175", handBack("cpu-1-9" to "109000"))
    }

    @Test
    fun `the usb sensor has its own trips and other sensors are ignored`() {
        assertEquals("0", handBack("usb-therm" to "46000"))
        assertEquals("65", handBack("usb-therm" to "47000"))
        assertEquals("90", handBack("usb-therm" to "60000"))
        assertEquals("0", handBack("cpu-1-0" to "95000", "cpu-1-9" to "40000"))
    }

    @Test
    fun `unreadable sensors give a brisk fan, never a stopped one`() {
        assertEquals("120", handBack())
        assertEquals("120", handBack("cpu-1-9" to "", "gpuss-0" to "-274000"))
    }

    @Test
    fun `a write that did not land prints nothing`() {
        assertEquals("", sh(KernelFan.handBackCommand("${tmp.root}/missing/pwm1", tmp.root.path)))
    }

    @Test
    fun `discovery finds the pwm fan by name and leaves AYN's own fan alone`() {
        val root = tmp.newFolder()
        for ((i, name) in listOf("battery", "pwmfan").withIndex()) {
            File(root, "hwmon$i").apply { mkdirs() }.let { File(it, "name").writeText("$name\n"); File(it, "pwm1").writeText("0\n") }
        }
        val ayn = File(root, "duty")
        val cmd = KernelFan.discoverCommand(root.path, ayn.path)
        assertEquals("$root/hwmon1", KernelFan.parseDir(sh(cmd)))
        ayn.writeText("0")
        assertNull(KernelFan.parseDir(sh(cmd)))
    }

    @Test
    fun `the kernel fan offers System and Custom on a 0-255 scale`() {
        val h = FanHardware.kernel("/sys/class/hwmon/hwmon3")
        assertEquals("/sys/class/hwmon/hwmon3/pwm1", h.dutyPath)
        assertEquals(255, h.fixedPeriod)
        assertTrue(h.kernelGoverned)
        assertFalse(h.hasVendorModes)
        assertEquals(listOf("System", "Custom"), h.modes.map { it.label })
        assertEquals(FanController.SMART, h.normalizeMode(FanController.SPORT))
        assertFalse(FanHardware.AYN.kernelGoverned)
        assertFalse(FanHardware.ayaneo("hwmon0").kernelGoverned)
    }
}
