package com.kei.pulse.model

import com.kei.pulse.data.FanController
import com.kei.pulse.data.FanMode

/**
 * Where a device's fan lives and what its firmware lets PULSE do with it. Two families:
 *
 *  - **AYN / Retroid** ([AYN]): a MAX31760 behind `/sys/class/gpio5_pwm2/` (duty 0..`period`=50000, a power switch
 *    `state`), plus the vendor's fan MODES in `Settings.System fan_mode` (Silent 1 / Smart 4 / Sport 5; PULSE's Custom
 *    writes 6 = manual passthrough). Unchanged from every earlier PULSE.
 *  - **AYANEO** ([ayaneo]): a standard Linux pwm-fan (`hwmon/hwmonN/pwm1` 0–255, `fan1_input` a working RPM sensor).
 *    There is no fan-mode setting: AYANEO's own app keeps whatever fan mode the user picked there by re-writing `pwm1`
 *    every 5 s (measured on the Pocket FIT Elite, 2026-11-26). PULSE offers that as the "AYANEO" mode (PULSE hands off)
 *    and its own Custom fan, whose 120 ms re-pin catches AYANEO's 5 s writes — the same way it catches the Odin
 *    vendor's duty slams. If PULSE stops or dies, AYANEO takes the fan back within 5 s by itself.
 *
 *  - **LineageOS on AYN and Retroid** ([kernel]): a pwm-fan the kernel's thermal governor drives ([KernelFan]). Found
 *    through root ([detectKernelFan]), because apps cannot read hwmon there. Letting go needs a write. Only devices with
 *    a [KernelFan.Table] get it: without one PULSE could not hand the fan back at the right speed.
 *
 * On a fan without vendor modes, the mode numbers PULSE uses everywhere still mean the same thing: [FanController.CUSTOM]
 * = PULSE drives the fan, [FanController.SMART] = the vendor does ([normalizeMode] folds Silent/Sport into it).
 */
data class FanHardware(
    val name: String,
    /** The fan speed node PULSE writes (0..period). */
    val dutyPath: String,
    /** The node holding the speed scale, or null when it is fixed ([fixedPeriod]). */
    val periodPath: String?,
    val fixedPeriod: Int,
    /** Fan speed readback (AYN: an unreliable tach; AYANEO: real RPM). */
    val speedPath: String,
    /** The fan's power switch (AYN `state`), or null when there is none. */
    val statePath: String?,
    /** The vendor fan-mode `Settings.System` key, or null when PULSE cannot set the vendor's modes. */
    val modeKey: String?,
    /** The modes PULSE offers on this fan. */
    val modes: List<FanMode>,
    /** Set when the kernel's thermal governor owns the fan while PULSE does not, and must be handed it ([KernelFan]). */
    val kernelTable: KernelFan.Table? = null,
) {
    val kernelGoverned: Boolean get() = kernelTable != null

    val hasVendorModes: Boolean get() = modeKey != null

    /** A mode PULSE can actually run here: without vendor modes, everything but Custom means "the vendor's fan". */
    fun normalizeMode(mode: Int): Int =
        if (hasVendorModes || mode == FanController.CUSTOM) mode else FanController.SMART

    companion object {
        val AYN = FanHardware(
            name = "AYN gpio5_pwm2",
            dutyPath = "/sys/class/gpio5_pwm2/duty",
            periodPath = "/sys/class/gpio5_pwm2/period",
            fixedPeriod = 50_000,
            speedPath = "/sys/class/gpio5_pwm2/speed",
            statePath = "/sys/class/gpio5_pwm2/state",
            modeKey = "fan_mode",
            modes = listOf(
                FanMode(FanController.SILENT, "Silent"),
                FanMode(FanController.SMART, "Smart"),
                FanMode(FanController.SPORT, "Sport"),
                FanMode(FanController.CUSTOM, "Custom"),
            ),
        )

        const val AYANEO_HWMON_DIR = "/sys/devices/platform/soc/soc:pwm-fan/hwmon"

        fun ayaneo(hwmon: String): FanHardware = FanHardware(
            name = "AYANEO pwm-fan",
            dutyPath = "$AYANEO_HWMON_DIR/$hwmon/pwm1",
            periodPath = null,
            fixedPeriod = 255,
            speedPath = "$AYANEO_HWMON_DIR/$hwmon/fan1_input",
            statePath = null,
            modeKey = null,
            modes = listOf(FanMode(FanController.SMART, "AYANEO"), FanMode(FanController.CUSTOM, "Custom")),
        )

        /** AYANEO hardware gets its pwm-fan (the listed hwmon dir, else hwmon0); everything else, unknown included, AYN. */
        fun resolve(manufacturer: String?, hwmonDirs: List<String>?): FanHardware =
            if (manufacturer?.trim()?.equals("AYANEO", ignoreCase = true) == true) {
                ayaneo(hwmonDirs.orEmpty().filter { it.startsWith("hwmon") }.minOrNull() ?: "hwmon0")
            } else {
                AYN
            }

        fun kernel(hwmonDir: String, table: KernelFan.Table): FanHardware = FanHardware(
            name = "kernel pwm-fan",
            dutyPath = "$hwmonDir/pwm1",
            periodPath = null,
            fixedPeriod = 255,
            speedPath = "$hwmonDir/fan1_input", // absent: the device trees wire up no tach, so it reads as no RPM
            statePath = null,
            modeKey = null,
            modes = listOf(FanMode(FanController.SMART, "System"), FanMode(FanController.CUSTOM, "Custom")),
            kernelTable = table,
        )

        @Volatile private var detected: FanHardware? = null

        /**
         * Look for a kernel-driven pwm-fan with [run] (a root shell) on [device], a LineageOS codename. [com.kei.pulse.root.SuRoot] calls this inside its root
         * check, so by the time anything can use root the fan is already known.
         */
        fun detectKernelFan(device: String?, run: (String) -> String?): FanHardware? {
            val table = KernelFan.tableFor(device) ?: return null
            val dir = runCatching { KernelFan.parseDir(run(KernelFan.discoverCommand())) }.getOrNull() ?: return null
            return kernel(dir, table).also { detected = it }
        }

        /** This device's fan. JVM unit tests (no Build values) get [AYN]. */
        val current: FanHardware get() = detected ?: byManufacturer

        private val byManufacturer: FanHardware by lazy {
            runCatching {
                resolve(android.os.Build.MANUFACTURER, java.io.File(AYANEO_HWMON_DIR).list()?.toList())
            }.getOrDefault(AYN)
        }
    }
}
