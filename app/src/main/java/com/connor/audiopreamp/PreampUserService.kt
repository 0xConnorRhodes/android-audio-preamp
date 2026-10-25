package com.connor.audiopreamp

/**
 * Runs inside a Shizuku-spawned process (shell or root uid). Fallback host:
 * used only when the effect can't be inserted from the app's own process.
 *
 * Keep this class simple: Shizuku instantiates it directly and calls it over
 * binder — no framework types in fields beyond the engine.
 */
class PreampUserService : IPreampService.Stub() {

    private var engine: PreampEngine? = null
    private var lastError: String? = null
    private var gainMb: Int = 0

    override fun setGain(gainMb: Int) {
        this.gainMb = gainMb
        try {
            if (engine == null) engine = PreampEngine.create()
            engine!!.setGain(gainMb / 10f)
            lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            runCatching { engine?.release() }
            engine = null
        }
    }

    override fun clear() {
        runCatching { engine?.release() }
        engine = null
        lastError = null
    }

    override fun status(): String {
        val e = engine
        return when {
            lastError != null -> "error: $lastError"
            e != null -> "active ${gainMb / 10f} dB (${e.describe}, uid ${android.os.Process.myUid()}, Shizuku)"
            else -> "idle"
        }
    }
}
