package com.kei.pulse.data

import android.content.SharedPreferences
import com.kei.pulse.model.SysfsLedPlan
import com.kei.pulse.model.SysfsLedPlan.Node
import com.kei.pulse.model.SysfsLedPlan.NodeState
import com.kei.pulse.root.RootSupport

/**
 * The LineageOS side of [RgbController]: PULSE's Battery / Heat / Manual / Off on the kernel's multicolor stick LEDs
 * ([SysfsLedPlan] has the node layout and where it comes from). Used only where AYN's stock light settings are absent.
 *
 * Writes go through root. Unlike AYN's stock service, nothing on LineageOS keeps rewriting the LEDs (AynParts writes only
 * at boot and when its own screen changes them), so PULSE writes only when the color changes, plus a slow re-assert in
 * case the user changed them in AynParts meanwhile. The user's lights as they were before PULSE first lit them are
 * persisted, so Off restores them even after PULSE restarted.
 */
class SysfsLedLights(private val prefs: SharedPreferences?) {
    @Volatile private var nodes: List<Node>? = null
    @Volatile private var written: Map<String, NodeState>? = null
    @Volatile private var lastWriteMs = 0L

    /**
     * True when both sticks have multicolor LED nodes, null when root gave no answer (not cached: ask again later).
     */
    fun probe(): Boolean? {
        nodes?.let { return SysfsLedPlan.usable(it) }
        val reply = RootSupport.runRootCommandResult(SysfsLedPlan.DISCOVER_COMMAND)
        if (reply.isFailure) return null
        val found = SysfsLedPlan.parseNodes(reply.getOrNull())
        nodes = found
        PulseLog.d(TAG, "sysfs stick LEDs: ${found.joinToString { "${it.name}(max ${it.maxBrightness})" }.ifEmpty { "none" }}")
        return SysfsLedPlan.usable(found)
    }

    private fun available(): Boolean = probe() == true

    /** Light both sticks in (r,g,b) at [level] 0..1. */
    fun show(r: Int, g: Int, b: Int, level: Float) = showPair(r, g, b, level, r, g, b, level)

    /** Each stick its own color and level. */
    fun showPair(lr: Int, lg: Int, lb: Int, leftLevel: Float, rr: Int, rg: Int, rb: Int, rightLevel: Float) {
        if (!available()) return
        val all = nodes ?: return
        if (!captureOriginal(all)) return // never overwrite lights that could not be saved first
        val want = all.associate { n ->
            n.name to if (n.isLeft) SysfsLedPlan.lit(n, lr, lg, lb, leftLevel) else SysfsLedPlan.lit(n, rr, rg, rb, rightLevel)
        }
        val now = System.currentTimeMillis()
        if (want == written && now - lastWriteMs < REASSERT_MS) return
        val r = RootSupport.runRootStatements(SysfsLedPlan.writes(want))
        lastWriteMs = now
        if (r.isFailure) {
            PulseLog.w(TAG, "write failed: ${r.exceptionOrNull()?.message}")
            written = null
            return
        }
        val changed = want != written
        written = want
        prefs?.edit()?.putString(PREF_LAST, SysfsLedPlan.serialize(want))?.apply()
        if (changed) PulseLog.d(TAG, "show ${SysfsLedPlan.serialize(want)}")
    }

    /** A lit mode was picked: remember the user's lights first. */
    fun switchLightsOnForPick() {
        if (!available()) return
        nodes?.let { captureOriginal(it) }
    }

    /** Hand the lights back as they were before PULSE lit them. */
    fun off() {
        if (!available()) return
        val original = SysfsLedPlan.parseStates(prefs?.getString(PREF_ORIG, null))
        if (original.isEmpty()) return // PULSE never lit them
        RootSupport.runRootStatements(SysfsLedPlan.writes(original))
        prefs?.edit()?.remove(PREF_ORIG)?.remove(PREF_LAST)?.apply()
        written = null
        PulseLog.d(TAG, "off -> ${SysfsLedPlan.serialize(original)}")
    }

    /** The user's lights before PULSE first lit them, persisted until Off. False = they could not be read. */
    private fun captureOriginal(all: List<Node>): Boolean {
        if (prefs?.getString(PREF_ORIG, null) != null) return true
        val current = SysfsLedPlan.parseStates(RootSupport.runRootCommand(SysfsLedPlan.readCommand(all)))
        if (current.size != all.size) return false
        val serialized = SysfsLedPlan.serialize(current)
        prefs?.edit()?.putString(PREF_ORIG, serialized)?.apply()
        PulseLog.d(TAG, "captured the user's lights: $serialized")
        return true
    }

    companion object {
        private const val TAG = "PulseRgb"
        private const val REASSERT_MS = 30_000L
        private const val PREF_ORIG = "sysfs_orig_lights"
        private const val PREF_LAST = "sysfs_pulse_lights"
    }
}
