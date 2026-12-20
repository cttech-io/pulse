package com.kei.pulse.root

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root through a granted `su` (Magisk, KernelSU, APatch, LineageOS su addon) — the fallback for rooted devices whose
 * firmware has neither AYN's PServer nor AYANEO's xsu helper, e.g. an Odin 2 Portal running LineageOS.
 *
 * One long-lived root shell is started and fed one command per call, with an end marker after each so the reader
 * knows where that command's output stops. Starting `su` per call would cost a process spawn (and, on some root
 * managers, a toast or log entry) every time, and PULSE makes several root calls a second in-game.
 *
 * Replies match PServer's: the command's whole stdout, trimmed; blank or `null` = no value. The command's stderr is
 * discarded so it can never leak into a parsed value.
 *
 * Availability is decided once per process by actually running `id` through `su` (this is also what triggers the root
 * manager's grant prompt). It is probed lazily on the first root call, which always runs off the main thread, so the
 * prompt can never block the UI thread; see [probeAsync] for the early, background probe at app start.
 */
object SuRoot {

    /** Where su usually lives. KernelSU has no file here for ungranted apps, so the probe also tries plain `su`. */
    private val SU_PATHS = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su", "/su/bin/su", "/vendor/bin/su",
    )

    /** Long enough for a person to answer the root manager's grant prompt on the first call. */
    private const val PROBE_SECONDS = 30L

    /** A single call that outlives this kills the shell; the next call starts a fresh one. */
    private const val WAIT_SECONDS = 10L

    @Volatile private var probed: Boolean? = null

    /** True once `su` has been shown to give uid 0. Never blocks: false until [probe] has succeeded. */
    val availableNow: Boolean get() = probed == true

    /**
     * True when a granted `su` runs commands as root. Blocks on the first call while the grant prompt is up, so only
     * call this from a background thread (every root caller in PULSE already runs on Dispatchers.IO).
     */
    val available: Boolean get() = probed ?: probe()

    @Synchronized
    fun probe(): Boolean {
        probed?.let { return it }
        val ok = runCatching { Session.run("id -u", PROBE_SECONDS).trim() == "0" }.getOrDefault(false)
        probed = ok
        com.kei.pulse.data.PulseLog.i(TAG, "su probe: ${if (ok) "root granted" else "no root"}")
        return ok
    }

    /** Probe on a background thread so the grant prompt shows at launch and [availableNow] is ready for the UI. */
    fun probeAsync(onDone: (Boolean) -> Unit = {}) {
        if (probed != null) { onDone(probed == true); return }
        Thread({ onDone(probe()) }, "pulse-su-probe").apply { isDaemon = true }.start()
    }

    /** True when an su binary is visible to this app (a cheap hint only; KernelSU hides it until granted). */
    fun binaryPresent(): Boolean = SU_PATHS.any { runCatching { File(it).exists() }.getOrDefault(false) }

    fun execute(command: String): Result<String?> {
        if (!available) return Result.failure(IllegalStateException("su not available"))
        return runCatching { Session.run(command, WAIT_SECONDS) }.map { decode(it) }
    }

    /** PServer-shaped reply: whole stdout trimmed; blank or `null` = no value. */
    fun decode(stdout: String): String? = stdout.trim().takeUnless { it.isEmpty() || it == "null" }

    fun endMarker(seq: Long): String = "__PULSE_SU_END_${seq}__"

    /**
     * What the root shell is sent for one call. The command runs in a subshell (so an `exit` or `cd` in it can't end or
     * move the session) with stdin closed (so nothing can swallow the following lines), stderr dropped, and the marker
     * printed on its own line afterwards.
     */
    fun sessionLine(command: String, seq: Long): String =
        "( $command\n) </dev/null 2>/dev/null; echo; echo '${endMarker(seq)}'\n"

    private object Session {
        private var process: Process? = null
        private var writer: java.io.Writer? = null
        private var reader: java.io.BufferedReader? = null
        private var seq = 0L
        private val killer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "pulse-su-watch").apply { isDaemon = true }
        }

        @Synchronized
        fun run(command: String, timeoutSeconds: Long): String = runCatching {
            val (w, r) = ensureStarted()
            val n = ++seq
            val marker = endMarker(n)
            val proc = process
            val watch = killer.schedule({ proc?.destroy() }, timeoutSeconds, TimeUnit.SECONDS)
            try {
                w.write(sessionLine(command, n))
                w.flush()
                val lines = ArrayList<String>()
                while (true) {
                    val line = r.readLine() ?: throw IllegalStateException("su shell ended")
                    if (line == marker) break
                    lines.add(line)
                }
                // The `echo` before the marker adds one blank line (and ends any unterminated last line); drop it.
                if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
                lines.joinToString("\n")
            } finally {
                watch.cancel(false)
            }
        }.onFailure { reset() }.getOrThrow()

        private fun ensureStarted(): Pair<java.io.Writer, java.io.BufferedReader> {
            val p = process
            val w = writer
            val r = reader
            if (p != null && w != null && r != null && p.isAlive) return w to r
            reset()
            val started = startSu()
            process = started
            writer = started.outputStream.bufferedWriter()
            reader = started.inputStream.bufferedReader()
            // The su shell's own stderr (root manager noise) is drained so it can't fill the pipe and stall the shell.
            Thread({ runCatching { val buf = ByteArray(1024); val es = started.errorStream; while (es.read(buf) >= 0) Unit } }, "pulse-su-err")
                .apply { isDaemon = true }.start()
            return writer!! to reader!!
        }

        private fun startSu(): Process {
            val candidates = SU_PATHS.filter { runCatching { File(it).exists() }.getOrDefault(false) } + "su"
            var last: Throwable? = null
            for (bin in candidates) {
                try {
                    return ProcessBuilder(bin).start()
                } catch (t: Throwable) {
                    last = t
                }
            }
            throw last ?: IllegalStateException("no su binary")
        }

        private fun reset() {
            runCatching { process?.destroy() }
            process = null
            writer = null
            reader = null
        }
    }

    private const val TAG = "PulseSu"
}
