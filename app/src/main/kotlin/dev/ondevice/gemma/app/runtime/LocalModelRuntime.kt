package dev.ondevice.gemma.app.runtime

import dev.ondevice.gemma.app.data.LocalModelConfig
import dev.ondevice.gemma.config.AgentConfig
import dev.ondevice.gemma.llm.LlamaCppEngine
import java.io.File

/**
 * Process-level holder for the active on-device llama.cpp / MiniCPM engine.
 * Sharing one warm engine between Chat mode and Operate mode avoids loading
 * two gigabyte-scale GGUF copies into mobile RAM simultaneously.
 */
object LocalModelRuntime {
    private val lock = Any()
    private var engine: LlamaCppEngine? = null
    private var engineKey: String = ""

    fun acquire(config: LocalModelConfig): LlamaCppEngine = synchronized(lock) {
        val mmproj = if (config.useVision && config.mmprojPath.isNotBlank() && File(config.mmprojPath).isFile) {
            config.mmprojPath
        } else {
            ""
        }
        val key = "${config.modelPath}|$mmproj|${config.contextWindow}|${config.useGpu}"
        val existing = engine
        if (existing != null && engineKey == key) return existing
        existing?.close()
        val created = LlamaCppEngine(
            modelPath = config.modelPath,
            config = AgentConfig(
                modelId = File(config.modelPath).name,
                contextWindow = config.contextWindow,
            ),
            mmprojPath = mmproj,
            useGpu = config.useGpu,
        )
        engine = created
        engineKey = key
        created
    }

    fun cancel() = synchronized(lock) {
        engine?.cancel()
    }

    fun release() = synchronized(lock) {
        engine?.close()
        engine = null
        engineKey = ""
    }
}
