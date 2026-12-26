package com.kei.pulse.model

/**
 * The fan on LineageOS for AYN and Retroid handhelds: a standard Linux `pwm-fan` (hwmon name `pwmfan`, `pwm1` 0..255) that
 * the KERNEL's thermal governor drives as a cooling device. There is no vendor fan service, no `fan_mode` and no
 * `gpio5_pwm2`.
 *
 * **Every device has the same fan levels ([LEVELS]) but different sensors driving them ([Table]).** Both come from
 * LineageOS's device trees, read 2026-12-26 (branch lineage-24.0, folder `moorechip/`):
 *  - android_kernel_ayn_qcs8550-devicetrees a4c9c54, `thermal/kalamap-moorechip-thermal.dtsi`
 *  - android_kernel_ayn_cq8725s-devicetrees 98b0cb0, `sunp-moorechip-thermal.dtsi`, `kerap-iot-moorechip-thermal.dtsi`
 *
 * **Handing the fan back takes a write.** The governor touches the fan only when a trip's target CHANGES, so a PULSE that
 * simply stopped would leave its last duty in place until the next trip crossing. [handBackCommand] therefore writes the
 * level the kernel's own table gives for the temperatures right now. Writing `pwm1` also updates the driver's idea of the
 * current level, so the governor carries on from there.
 *
 * The levels here are for RISING temperatures. The kernel also has hysteresis (it holds a level until the sensor drops
 * 2-10 °C below the trip), which is not modelled.
 */
object KernelFan {
    const val HWMON_CLASS = "/sys/class/hwmon"
    const val THERMAL_CLASS = "/sys/class/thermal"

    /** The device trees' `cooling-levels`: the pwm value of each cooling state 0..8. */
    val LEVELS = listOf(0, 40, 65, 75, 90, 100, 120, 150, 175)

    /** The state used when no fan-driving sensor can be read: brisk, because the temperature is unknown. */
    const val BLIND_STATE = 6

    /** At or above [milliC] the kernel wants cooling state [state]. */
    data class Trip(val milliC: Int, val state: Int)

    /** The sensors that drive the fan on [devices] (LineageOS codenames): thermal zone type to its trips, ascending. */
    data class Table(val name: String, val devices: Set<String>, val zones: Map<String, List<Trip>>)

    /** GPU sensors: state 1 at 50 °C, one more every 5 °C, state 8 at 85 °C. */
    private val GPU = (1..8).map { Trip(45_000 + it * 5_000, it) }

    /** CPU sensors: the same steps, but starting at state 2 (55 °C). */
    private val CPU = GPU.drop(1)

    private fun table(name: String, devices: Set<String>, cpu: List<String>, extra: Map<String, List<Trip>> = emptyMap()) =
        Table(name, devices, cpu.associateWith { CPU } + listOf("gpuss-0", "gpuss-1").associateWith { GPU } + extra)

    val TABLES = listOf(
        table(
            "SD 8 Gen 2", setOf("odin2", "odin2mini", "odin2portal", "odin2thor", "RP6", "RPN"),
            cpu = listOf("cpu-1-9", "cpu-1-10"),
            extra = mapOf("usb-therm" to listOf(Trip(47_000, 2), Trip(52_000, 4))),
        ),
        table(
            "Odin 3", setOf("odin3", "odin3portal"),
            cpu = listOf("cpu-0-0-0", "cpu-0-5-0"),
            extra = mapOf("sys-therm-11" to listOf(Trip(43_000, 7), Trip(45_000, 8))), // its trips are named "thmbat"
        ),
        table("Retroid Pocket Duo", setOf("RPDuo"), cpu = listOf("cpu-2-0-0", "cpu-2-0-1")),
    )

    /** The table for a LineageOS codename (`Build.DEVICE`), or null: PULSE leaves a fan it has no table for alone. */
    fun tableFor(device: String?): Table? =
        device?.trim()?.let { d -> TABLES.firstOrNull { t -> t.devices.any { it.equals(d, ignoreCase = true) } } }

    /** Prints the pwm-fan's hwmon directory, or nothing. A device with AYN's own fan node keeps AYN's path. */
    fun discoverCommand(hwmonClass: String = HWMON_CLASS, aynDuty: String = FanHardware.AYN.dutyPath): String =
        "[ -e $aynDuty ] && exit 0; for h in $hwmonClass/hwmon*; do n=; read -r n < \$h/name; " +
            "[ \"\$n\" = pwmfan ] && [ -e \$h/pwm1 ] && echo \$h && exit 0; done"

    /** The directory from a [discoverCommand] reply, or null for anything that is not one. */
    fun parseDir(reply: String?): String? = reply?.trim()?.takeIf { DIR.matches(it) }

    /** Prints `type=milliC ` for each of [table]'s sensors on one line. */
    fun readCommand(table: Table, thermalClass: String = THERMAL_CLASS): String = """
        for z in $thermalClass/thermal_zone*; do
          y=; t=
          read -r y < ${'$'}z/type
          case "${'$'}y" in ${table.zones.keys.joinToString("|")}) ;; *) continue ;; esac
          read -r t < ${'$'}z/temp
          echo -n "${'$'}y=${'$'}t "
        done
        echo
    """.trimIndent()

    /** Sensor readings from a [readCommand] reply; unreadable or impossible ones (0 or below) are left out. */
    fun parseTemps(reply: String?): Map<String, Int> =
        reply.orEmpty().trim().split(Regex("\\s+")).mapNotNull { entry ->
            val t = entry.substringAfter('=', "").toIntOrNull()
            if (t == null || t <= 0) null else entry.substringBefore('=') to t
        }.toMap()

    /** The cooling state the kernel's table gives for [temps]; [BLIND_STATE] when none of its sensors was read. */
    fun stateFor(table: Table, temps: Map<String, Int>): Int =
        table.zones.mapNotNull { (zone, trips) ->
            temps[zone]?.let { t -> trips.lastOrNull { t >= it.milliC }?.state ?: 0 }
        }.maxOrNull() ?: BLIND_STATE

    /** The lowest fan percent whose pwm value is at least the kernel's level for [state]. */
    fun percentFor(state: Int): Int = (LEVELS[state] * 100 + 254) / 255

    /**
     * Shell that writes the kernel's own level for the current temperatures to [dutyPath] and prints the value read back.
     * The same rule as [stateFor], in shell because the deadman must run it without PULSE.
     */
    fun handBackCommand(table: Table, dutyPath: String, thermalClass: String = THERMAL_CLASS): String {
        val cases = table.zones.entries.joinToString("\n") { (zone, trips) ->
            "    $zone) s=\"${trips.joinToString(" ") { "${it.milliC}:${it.state}" }}\" ;;"
        }
        return """
            |m=-1
            |for z in $thermalClass/thermal_zone*; do
            |  y=; t=
            |  read -r y < ${'$'}z/type
            |  case "${'$'}y" in
            |$cases
            |    *) continue ;;
            |  esac
            |  read -r t < ${'$'}z/temp
            |  [ "${'$'}t" -gt 0 ] || continue
            |  [ ${'$'}m -lt 0 ] && m=0
            |  for p in ${'$'}s; do
            |    [ "${'$'}t" -ge ${'$'}{p%:*} ] && [ ${'$'}{p#*:} -gt ${'$'}m ] && m=${'$'}{p#*:}
            |  done
            |done
            |[ ${'$'}m -lt 0 ] && m=$BLIND_STATE
            |set -- ${LEVELS.joinToString(" ")}
            |shift ${'$'}m
            |echo ${'$'}1 > $dutyPath
            |r=; read -r r < $dutyPath
            |[ "${'$'}r" = "${'$'}1" ] && echo ${'$'}r
        """.trimMargin()
    }

    private val DIR = Regex("[A-Za-z0-9_./-]+/hwmon[0-9]+")
}
