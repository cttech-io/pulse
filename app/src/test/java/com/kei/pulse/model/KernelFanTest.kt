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

    private val odin2 = KernelFan.tableFor("odin2portal")!!
    private val odin3 = KernelFan.tableFor("odin3portal")!!
    private val duo = KernelFan.tableFor("RPDuo")!!

    private fun zones(vararg zones: Pair<String, String>): File = tmp.newFolder().also { root ->
        zones.forEachIndexed { i, (type, temp) ->
            val z = File(root, "thermal_zone$i").apply { mkdirs() }
            File(z, "type").writeText("$type\n")
            File(z, "temp").writeText("$temp\n")
        }
    }

    /** The pwm the shell hands back, checked against the Kotlin rule Custom's floor uses. */
    private fun handBack(table: KernelFan.Table, vararg zones: Pair<String, String>): Int {
        val root = zones(*zones)
        val pwm = File(root, "pwm1").apply { writeText("51\n") }
        val reply = sh(KernelFan.handBackCommand(table, pwm.path, root.path))
        assertEquals("the reply is what the fan now holds", pwm.readText().trim(), reply)
        val temps = KernelFan.parseTemps(sh(KernelFan.readCommand(table, root.path)))
        assertEquals("shell and Kotlin agree", KernelFan.LEVELS[KernelFan.stateFor(table, temps)], reply.toInt())
        return reply.toInt()
    }

    @Test
    fun `every table follows its device tree's CPU and GPU trips`() {
        val gpu = mapOf(49_900 to 0, 50_000 to 40, 55_000 to 65, 60_000 to 75, 65_000 to 90, 70_000 to 100, 75_000 to 120, 80_000 to 150, 85_000 to 175, 109_000 to 175)
        val cpuZones = mapOf(odin2 to listOf("cpu-1-9", "cpu-1-10"), odin3 to listOf("cpu-0-0-0", "cpu-0-5-0"), duo to listOf("cpu-2-0-0", "cpu-2-0-1"))
        for ((table, cpus) in cpuZones) for ((t, pwm) in gpu) {
            for (z in listOf("gpuss-0", "gpuss-1")) assertEquals("${table.name} $z $t", pwm, handBack(table, z to "$t"))
            // The CPU sensors have no trip at 50 °C.
            for (z in cpus) assertEquals("${table.name} $z $t", if (t < 55_000) 0 else pwm, handBack(table, z to "$t"))
        }
    }

    @Test
    fun `the hottest demand wins and each device's extra sensor counts`() {
        assertEquals(100, handBack(odin2, "cpu-1-10" to "70000", "gpuss-1" to "61000"))
        assertEquals(0, handBack(odin2, "usb-therm" to "46999"))
        assertEquals(65, handBack(odin2, "usb-therm" to "47000"))
        assertEquals(90, handBack(odin2, "usb-therm" to "60000"))
        assertEquals(0, handBack(odin3, "sys-therm-11" to "42999"))
        assertEquals(150, handBack(odin3, "sys-therm-11" to "43000", "gpuss-0" to "51000"))
        assertEquals(175, handBack(odin3, "sys-therm-11" to "45000"))
    }

    @Test
    fun `sensors of another device are ignored`() {
        assertEquals(0, handBack(odin3, "cpu-1-9" to "95000", "usb-therm" to "60000", "cpu-0-0-0" to "40000"))
        assertEquals(0, handBack(odin2, "sys-therm-11" to "50000", "cpu-0-0-0" to "95000", "cpu-1-9" to "40000"))
    }

    @Test
    fun `unreadable sensors give a brisk fan, never a stopped one`() {
        for (t in KernelFan.TABLES) {
            assertEquals(120, handBack(t))
            assertEquals(120, handBack(t, "gpuss-1" to "", "gpuss-0" to "-274000"))
        }
    }

    @Test
    fun `tables are picked by LineageOS codename and unknown devices get no fan`() {
        assertEquals("Odin 3", KernelFan.tableFor("odin3")?.name)
        for (d in listOf("odin2", "odin2mini", "odin2portal", "odin2thor", "RP6", "RPN")) assertEquals(odin2, KernelFan.tableFor(d))
        for (d in listOf(null, "", "odin_m0", "kalama")) assertNull(KernelFan.tableFor(d))
        assertNull(FanHardware.detectKernelFan("somephone") { "/sys/class/hwmon/hwmon3" })
    }

    @Test
    fun `Custom's floor is never slower than the kernel's level`() {
        for ((state, pwm) in KernelFan.LEVELS.withIndex()) {
            assertTrue("state $state", FanCurve.percentToDuty(KernelFan.percentFor(state), 255) >= pwm)
        }
        assertEquals(69, KernelFan.percentFor(8))
    }

    @Test
    fun `a write that did not land prints nothing`() {
        assertEquals("", sh(KernelFan.handBackCommand(odin3, "${tmp.root}/missing/pwm1", tmp.root.path)))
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
        val h = FanHardware.kernel("/sys/class/hwmon/hwmon3", odin3)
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
