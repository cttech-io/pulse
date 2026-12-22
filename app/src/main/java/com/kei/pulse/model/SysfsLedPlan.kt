package com.kei.pulse.model

/**
 * Joystick lights driven straight through the kernel's multicolor LED class — what LineageOS exposes on AYN handhelds
 * (Odin 2 / Odin 2 Portal / Odin 2 Mini / Thor), where AYN's stock `Settings.System` light keys do not exist.
 *
 * LineageOS's own AynParts drives the same nodes (android_hardware_ayn, `LightUtils.applyToHardware`):
 *
 *   /sys/class/leds/left:stick, right:stick          one RGB LED group per stick, or
 *   /sys/class/leds/left:stick:0..3, right:stick:0..3  four separately addressable LEDs per stick
 *   <node>/multi_intensity = "R G B"                  0..255 per channel
 *   <node>/brightness      = 0..max_brightness        overall level (0 = off)
 *
 * PULSE writes every node of a stick with the same color, so both layouts behave the same. The pieces here are pure
 * (parsing replies, building shell statements) so they are unit-tested; [com.kei.pulse.data.SysfsLedLights] runs them.
 */
object SysfsLedPlan {
    const val LED_DIR = "/sys/class/leds"

    /**
     * One root call that lists the stick LED nodes as `name=max_brightness` on ONE line (some root channels return only
     * the first stdout line). A node without `multi_intensity` is not a multicolor LED and is skipped.
     */
    const val DISCOVER_COMMAND =
        "for d in $LED_DIR/left:stick* $LED_DIR/right:stick*; do " +
            "[ -e \"\$d/multi_intensity\" ] && printf '%s=%s ' \"\${d##*/}\" \"\$(cat \"\$d/max_brightness\")\"; " +
            "done 2>/dev/null; echo"

    /** A node PULSE drives, with its `max_brightness`. */
    data class Node(val name: String, val maxBrightness: Int) {
        val isLeft: Boolean get() = name.startsWith("left:stick")
        val isRight: Boolean get() = name.startsWith("right:stick")
    }

    /** What one node showed: its `multi_intensity` (R G B) and `brightness`. */
    data class NodeState(val r: Int, val g: Int, val b: Int, val brightness: Int)

    /** Nodes from a [DISCOVER_COMMAND] reply. Names outside the stick pattern, and malformed entries, are dropped. */
    fun parseNodes(reply: String?): List<Node> =
        reply.orEmpty().trim().split(Regex("\\s+")).mapNotNull { entry ->
            val name = entry.substringBefore('=', "")
            val max = entry.substringAfter('=', "").toIntOrNull()
            if (!NAME.matches(name) || max == null || max <= 0) null else Node(name, max)
        }.distinctBy { it.name }

    /** Usable only when both sticks have at least one node. */
    fun usable(nodes: List<Node>): Boolean = nodes.any { it.isLeft } && nodes.any { it.isRight }

    /** One root call reading every node's state as `name=R,G,B,brightness;` on one line. */
    fun readCommand(nodes: List<Node>): String = buildString {
        append("for n in")
        nodes.forEach { append(" '").append(it.name).append('\'') }
        append("; do d=$LED_DIR/\$n; printf '%s=%s,%s;' \"\$n\" \"\$(cat \"\$d/multi_intensity\" | tr ' ' ',')\" ")
        append("\"\$(cat \"\$d/brightness\")\"; done 2>/dev/null; echo")
    }

    /** States from a [readCommand] (or [serialize]d) reply; nodes it can't read are left out. */
    fun parseStates(reply: String?): Map<String, NodeState> =
        reply.orEmpty().trim().split(';').mapNotNull { entry ->
            val name = entry.substringBefore('=', "").trim()
            val v = entry.substringAfter('=', "").split(',').map { it.trim().toIntOrNull() }
            if (!NAME.matches(name) || v.size != 4 || v.any { it == null }) null
            else name to NodeState(v[0]!!, v[1]!!, v[2]!!, v[3]!!)
        }.toMap()

    fun serialize(states: Map<String, NodeState>): String =
        states.entries.sortedBy { it.key }.joinToString(";") { (n, s) -> "$n=${s.r},${s.g},${s.b},${s.brightness}" }

    /** The kernel brightness for a 0..1 [level]: never 0 for a level above 0, so a dim pick still lights. */
    fun brightnessFor(level: Float, max: Int): Int {
        val l = level.coerceIn(0f, 1f)
        if (l == 0f) return 0
        return (l * max).toInt().coerceIn(1, max)
    }

    /** The state to show on [node] for color (r,g,b) at [level] 0..1. */
    fun lit(node: Node, r: Int, g: Int, b: Int, level: Float): NodeState =
        NodeState(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255), brightnessFor(level, node.maxBrightness))

    /**
     * Shell statements that make each node show its [want] state. The color goes first: the kernel recomputes the
     * channels from both values, so writing brightness last lands the final mix in one step.
     */
    fun writes(want: Map<String, NodeState>): List<String> = want.entries.sortedBy { it.key }.flatMap { (n, s) ->
        listOf(
            "echo '${s.r} ${s.g} ${s.b}' > '$LED_DIR/$n/multi_intensity'",
            "echo ${s.brightness} > '$LED_DIR/$n/brightness'",
        )
    }

    private val NAME = Regex("(left|right):stick(:[0-9]+)?")
}
