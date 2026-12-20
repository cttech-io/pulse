package com.kei.pulse.root

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.Parcel
import java.nio.charset.Charset

@SuppressLint("DiscouragedPrivateApi", "PrivateApi")
class RootExec {

    private val binder: IBinder?
    var pServerAvailable: Boolean = false
        private set

    init {
        binder = runCatching {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getDeclaredMethod("getService", String::class.java)
            val rawBinder = getService.invoke(serviceManager, "PServerBinder") as IBinder
            pServerAvailable = true
            rawBinder
        }.getOrDefault(null)
    }

    /**
     * True when SOME root backend can run commands: AYN's PServer, else AYANEO's own xsu helper ([XsuRoot]), else a
     * granted `su` ([SuRoot]). Gate root work on this; [pServerAvailable] names PServer specifically. On the main thread
     * the su probe is never waited for (it may be showing the root manager's grant prompt): only a finished, successful
     * probe counts there.
     */
    val rootAvailable: Boolean
        get() = pServerAvailable || XsuRoot.available ||
            (if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) SuRoot.availableNow else SuRoot.available)

    fun executeAsRoot(cmd: String): Result<String?> {
        if (binder == null) {
            if (XsuRoot.available) return XsuRoot.execute(cmd)
            if (SuRoot.available) return SuRoot.execute(cmd)
            return Result.failure(IllegalStateException("No root backend (PServer, xsu or su) available"))
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeStringArray(arrayOf(cmd, "1"))
            binder.transact(0, data, reply, 0)
            Result.success(decodeReply(reply))
        } catch (throwable: Throwable) {
            Result.failure(throwable)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun decodeReply(reply: Parcel): String? {
        return reply.createByteArray()
            ?.toString(Charset.defaultCharset())
            ?.trim()
            ?.let { value -> if (value == "null") null else value }
    }
}
