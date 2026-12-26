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
 * Availability is decided by actually running `id` through `su` (this is also what triggers the root manager's grant
 * prompt). A grant holds for the process; a failure holds until [retry], because root is often granted afterwards. It is probed lazily on the first root call, which always runs off the main thread, so the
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

    /** Why the last probe failed, in words for the user; null while unprobed or once root is granted. */
    @Volatile var failureReason: String? = null
        private set

    /** True when a probe has finished without root (false while one is still waiting for an answer). */
    val failed: Boolean get() = probed == false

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
        val t0 = System.nanoTime()
        val reply = runCatching { Session.run("id -u", PROBE_SECONDS).trim() }
        val ok = reply.getOrNull() == "0"
        val timedOut = System.nanoTime() - t0 >= TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
        // Before `probed` is published: nothing can use root until the fan is known (its paths depend on this).
        if (ok) {
            val fan = com.kei.pulse.model.FanHardware.detectKernelFan(android.os.Build.DEVICE) { Session.run(it, WAIT_SECONDS) }
            com.kei.pulse.data.PulseLog.i(TAG, "kernel fan: ${fan?.let { "${it.dutyPath} (${it.kernelTable?.name} table)" } ?: "none"} on ${android.os.Build.DEVICE}")
        }
        failureReason = if (ok) null else describeFailure(reply, timedOut, Session.lastError)
        probed = ok
        com.kei.pulse.data.PulseLog.i(TAG, "su probe: ${if (ok) "root granted" else "no root ($failureReason)"}")
        return ok
    }

    /**
     * Ask again after a failed probe: the prompt may have come up at boot with nobody there to answer it, or root was
     * granted in the root manager since. Blocks like [probe]. Parts of PULSE settle on "no root" for the life of the
     * process, so the caller must restart the app when this turns a failure into a success.
     */
    @Synchronized
    fun retry(): Boolean {
        if (probed == false) probed = null
        return probe()
    }

    fun describeFailure(reply: Result<String>, timedOut: Boolean, stderr: String?): String {
        val detail = stderr?.trim()?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        return when {
            reply.isSuccess -> "su ran, but not as root: id said \"${reply.getOrNull()}\"$detail."
            timedOut -> "The root request wasn't answered in time$detail."
            reply.exceptionOrNull() is java.io.IOException && stderr == null ->
                "No usable su command was found (${reply.exceptionOrNull()?.message})."
            else -> "su refused the request$detail."
        }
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

        /** The last line the current su process wrote to stderr; blank = it said nothing, null = su never started. */
        @Volatile var lastError: String? = null
            private set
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
            lastError = null
            val started = startSu()
            lastError = ""
            process = started
            writer = started.outputStream.bufferedWriter()
            reader = started.inputStream.bufferedReader()
            // The su shell's own stderr (root manager noise) is drained so it can't fill the pipe and stall the shell.
            Thread({ runCatching { started.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) lastError = it.take(200) } } }, "pulse-su-err")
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
