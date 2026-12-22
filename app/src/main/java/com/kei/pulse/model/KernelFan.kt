package com.kei.pulse.model

/**
 * The fan on LineageOS for the AYN Odin 2 family: a standard Linux `pwm-fan` (hwmon name `pwmfan`, `pwm1` 0..255) that the
 * KERNEL's thermal governor drives as a cooling device. There is no AYN fan service, no `fan_mode` and no `gpio5_pwm2`.
 * From LineageOS's kernel sources (read 2026-12-22, `kalamap-moorechip-thermal.dtsi`, `pwm-fan.c`, `gov_step_wise.c`); not
 * yet confirmed on a device.
 *
 * **Handing the fan back takes a write.** The governor touches the fan only when a trip's target CHANGES, so a PULSE that
 * simply stopped would leave its last duty in place until the next trip crossing. [handBackCommand] therefore writes the
 * level the kernel's own table gives for the temperatures right now. Writing `pwm1` also updates the driver's idea of the
 * current level, so the governor carries on from there.
 */
object KernelFan {
    const val HWMON_CLASS = "/sys/class/hwmon"
    const val THERMAL_CLASS = "/sys/class/thermal"

    /** The device tree's `cooling-levels`: the pwm value of each cooling state 0..8. */
    val LEVELS = listOf(0, 40, 65, 75, 90, 100, 120, 150, 175)

    /** The state written when no fan-driving sensor can be read: brisk, because the temperature is unknown. */
    const val BLIND_STATE = 6

    /** Prints the pwm-fan's hwmon directory, or nothing. A device with AYN's own fan node keeps AYN's path. */
    fun discoverCommand(hwmonClass: String = HWMON_CLASS, aynDuty: String = FanHardware.AYN.dutyPath): String =
        "[ -e $aynDuty ] && exit 0; for h in $hwmonClass/hwmon*; do n=; read -r n < \$h/name; " +
            "[ \"\$n\" = pwmfan ] && [ -e \$h/pwm1 ] && echo \$h && exit 0; done"

    /** The directory from a [discoverCommand] reply, or null for anything that is not one. */
    fun parseDir(reply: String?): String? = reply?.trim()?.takeIf { DIR.matches(it) }

    /**
     * Shell that writes the kernel's own level for the current temperatures to [dutyPath] and prints the value read back.
     * The device tree's trips: CPU/GPU sensors step one state every 5 °C from 50 °C (state 1) to 85 °C (state 8); the USB
     * sensor asks for state 2 at 47 °C and state 4 at 52 °C.
     */
    fun handBackCommand(dutyPath: String, thermalClass: String = THERMAL_CLASS): String = """
        m=-1
        for z in $thermalClass/thermal_zone*; do
          y=; t=
          read -r y < ${'$'}z/type
          case "${'$'}y" in cpu-1-9|cpu-1-10|gpuss-0|gpuss-1|usb-therm) ;; *) continue ;; esac
          read -r t < ${'$'}z/temp
          [ "${'$'}t" -gt 0 ] || continue
          l=0
          if [ "${'$'}y" = usb-therm ]; then
            [ "${'$'}t" -ge 47000 ] && l=2
            [ "${'$'}t" -ge 52000 ] && l=4
          elif [ "${'$'}t" -ge 50000 ]; then
            l=${'$'}(( (t - 45000) / 5000 ))
          fi
          [ ${'$'}l -gt ${LEVELS.lastIndex} ] && l=${LEVELS.lastIndex}
          [ ${'$'}l -gt ${'$'}m ] && m=${'$'}l
        done
        [ ${'$'}m -lt 0 ] && m=$BLIND_STATE
        set -- ${LEVELS.joinToString(" ")}
        shift ${'$'}m
        echo ${'$'}1 > $dutyPath
        r=; read -r r < $dutyPath
        [ "${'$'}r" = "${'$'}1" ] && echo ${'$'}r
    """.trimIndent()

    private val DIR = Regex("[A-Za-z0-9_./-]+/hwmon[0-9]+")
}
