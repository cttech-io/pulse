package com.kei.pulse.model

import com.kei.pulse.model.SysfsLedPlan.Node
import com.kei.pulse.model.SysfsLedPlan.NodeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SysfsLedPlanTest {

    @Test
    fun `parses one group per stick`() {
        val nodes = SysfsLedPlan.parseNodes("left:stick=255 right:stick=255 \n")
        assertEquals(listOf(Node("left:stick", 255), Node("right:stick", 255)), nodes)
        assertTrue(SysfsLedPlan.usable(nodes))
    }

    @Test
    fun `parses four LEDs per stick`() {
        val reply = (0..3).joinToString(" ") { "left:stick:$it=255" } + " " + (0..3).joinToString(" ") { "right:stick:$it=255" }
        val nodes = SysfsLedPlan.parseNodes(reply)
        assertEquals(8, nodes.size)
        assertEquals(4, nodes.count { it.isLeft })
        assertTrue(SysfsLedPlan.usable(nodes))
    }

    @Test
    fun `drops junk and needs both sticks`() {
        assertEquals(emptyList<Node>(), SysfsLedPlan.parseNodes(""))
        assertEquals(emptyList<Node>(), SysfsLedPlan.parseNodes(null))
        assertEquals(emptyList<Node>(), SysfsLedPlan.parseNodes("left:strip=255 wled=4095 left:stick= left:stick=0"))
        assertFalse(SysfsLedPlan.usable(SysfsLedPlan.parseNodes("left:stick=255")))
    }

    @Test
    fun `brightness keeps a dim pick lit and caps at max`() {
        assertEquals(0, SysfsLedPlan.brightnessFor(0f, 255))
        assertEquals(1, SysfsLedPlan.brightnessFor(0.001f, 255))
        assertEquals(51, SysfsLedPlan.brightnessFor(0.2f, 255))
        assertEquals(255, SysfsLedPlan.brightnessFor(1.5f, 255))
    }

    @Test
    fun `writes color before brightness and quotes the paths`() {
        val cmds = SysfsLedPlan.writes(mapOf("left:stick" to NodeState(255, 0, 16, 85)))
        assertEquals(
            listOf(
                "echo '255 0 16' > '/sys/class/leds/left:stick/multi_intensity'",
                "echo 85 > '/sys/class/leds/left:stick/brightness'",
            ),
            cmds,
        )
    }

    @Test
    fun `state round-trips through the read format`() {
        val states = SysfsLedPlan.parseStates("left:stick=0,165,180,85;right:stick=255,0,0,0;\n")
        assertEquals(NodeState(0, 165, 180, 85), states["left:stick"])
        assertEquals(NodeState(255, 0, 0, 0), states["right:stick"])
        assertEquals(states, SysfsLedPlan.parseStates(SysfsLedPlan.serialize(states)))
        assertEquals(emptyMap<String, NodeState>(), SysfsLedPlan.parseStates("left:stick=1,2;"))
    }

    @Test
    fun `read command names every node and prints one line`() {
        val cmd = SysfsLedPlan.readCommand(listOf(Node("left:stick", 255), Node("right:stick:0", 255)))
        assertTrue(cmd.contains("'left:stick' 'right:stick:0'"))
        assertTrue(cmd.endsWith("; echo"))
    }

    /** Runs the real commands on a fake LED tree laid out like the Odin 2 Portal's: four LEDs per stick. */
    @Test
    fun `the shell commands discover, read and write a Portal-shaped tree`() {
        val root = java.nio.file.Files.createTempDirectory("leds").toFile()
        try {
            val names = listOf("left", "right").flatMap { side -> (0..3).map { "$side:stick:$it" } }
            (names + "vibrator").forEach { n ->
                val d = java.io.File(root, n).apply { mkdirs() }
                java.io.File(d, "max_brightness").writeText("255\n")
                java.io.File(d, "brightness").writeText("85\n")
                if (n != "vibrator") java.io.File(d, "multi_intensity").writeText("0 165 180\n")
            }
            fun sh(c: String): String {
                val fake = c.replace(SysfsLedPlan.LED_DIR, root.path)
                val p = ProcessBuilder("sh", "-c", fake).start()
                return p.inputStream.bufferedReader().readText().also { p.waitFor() }
            }
            val nodes = SysfsLedPlan.parseNodes(sh(SysfsLedPlan.DISCOVER_COMMAND))
            assertEquals(names, nodes.map { it.name })
            val before = SysfsLedPlan.parseStates(sh(SysfsLedPlan.readCommand(nodes)))
            assertEquals(names.associateWith { NodeState(0, 165, 180, 85) }, before)
            val want = nodes.associate { it.name to SysfsLedPlan.lit(it, 255, 0, 16, 0.2f) }
            SysfsLedPlan.writes(want).forEach { sh(it) }
            assertEquals(want, SysfsLedPlan.parseStates(sh(SysfsLedPlan.readCommand(nodes))))
        } finally {
            root.deleteRecursively()
        }
    }
}
