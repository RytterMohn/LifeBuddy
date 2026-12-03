package dev.ondevice.gemma.app.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File
import kotlin.math.roundToInt

data class DeviceHardwareProfile(
    val deviceName: String,
    val socName: String,
    val totalRamMb: Long,
    val availRamMb: Long,
    val freeStorageMb: Long,
    val cpuCores: Int,
    val isArm64: Boolean,
) {
    /** Maps Linux-reported total RAM (e.g. ~15100 MB on a 16 GB phone) to standard device tier in GB. */
    val ramTierGb: Int
        get() {
            val rawGb = totalRamMb / 1024.0
            return when {
                rawGb >= 20.0 -> 24
                rawGb >= 13.5 -> 16
                rawGb >= 9.5 -> 12
                rawGb >= 6.8 -> 8
                rawGb >= 4.8 -> 6
                else -> 4.coerceAtLeast(rawGb.roundToInt())
            }
        }
}

data class CatalogModelSpec(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    val badgeZh: String,
    val badgeEn: String,
    val summaryZh: String,
    val summaryEn: String,
    val minRamGb: Int,
    val modelFileName: String,
    val altModelFileNames: List<String> = emptyList(),
    val modelSizeBytes: Long,
    val mmprojFileName: String,
    val legacyMmprojSizeBytes: Long = 0L,
    val mmprojSizeBytes: Long,
    val modelScopeRepo: String,
    val huggingFaceRepo: String,
    val remoteModelPath: String,
    val remoteMmprojPath: String,
) {
    val totalSizeBytes: Long get() = modelSizeBytes + mmprojSizeBytes

    fun modelUrls(): List<String> = listOf(
        "https://modelscope.cn/models/$modelScopeRepo/resolve/master/$remoteModelPath",
        "https://huggingface.co/$huggingFaceRepo/resolve/main/$remoteModelPath",
    )

    fun mmprojUrls(): List<String> = listOf(
        "https://modelscope.cn/models/$modelScopeRepo/resolve/master/$remoteMmprojPath",
        "https://huggingface.co/$huggingFaceRepo/resolve/main/$remoteMmprojPath",
    )

    fun installedModelFile(modelsDir: File): File? {
        val candidates = listOf(modelFileName) + altModelFileNames
        return candidates.map { File(modelsDir, it) }
            .firstOrNull { it.isFile && it.length() > 64L * 1024 * 1024 }
    }

    fun installedMmprojFile(modelsDir: File): File? {
        val direct = File(modelsDir, mmprojFileName)
        if (direct.isFile && direct.length() > 64L * 1024 * 1024) return direct
        if (legacyMmprojSizeBytes > 0L) {
            val legacy = File(modelsDir, "mmproj-model-f16.gguf")
            if (legacy.isFile && legacy.length() == legacyMmprojSizeBytes) return legacy
        }
        return null
    }

    fun isInstalled(modelsDir: File): Boolean =
        installedModelFile(modelsDir) != null && installedMmprojFile(modelsDir) != null
}

object LocalModelCatalog {
    val all: List<CatalogModelSpec> = listOf(
        CatalogModelSpec(
            id = "minicpm-v-4.6-0.8b",
            titleZh = "MiniCPM-V 4.6 · 0.8B 极速版",
            titleEn = "MiniCPM-V 4.6 · 0.8B Lite",
            badgeZh = "4–6GB 内存适配",
            badgeEn = "For 4–6GB RAM",
            summaryZh = "体积最小、响应极快，适合小内存手机日常离线问答与相册识图。",
            summaryEn = "Smallest footprint and fastest startup for offline chat and photo Q&A.",
            minRamGb = 4,
            modelFileName = "MiniCPM-V-4_6-Q4_0.gguf",
            altModelFileNames = listOf("MiniCPM-V-4_6-Q4_K_M.gguf"),
            modelSizeBytes = 501_256_896L,
            mmprojFileName = "MiniCPM-V-4_6.mmproj.gguf",
            legacyMmprojSizeBytes = 1_108_746_944L,
            mmprojSizeBytes = 1_108_746_944L,
            modelScopeRepo = "OpenBMB/MiniCPM-V-4.6-gguf",
            huggingFaceRepo = "openbmb/MiniCPM-V-4.6-gguf",
            remoteModelPath = "MiniCPM-V-4_6-Q4_0.gguf",
            remoteMmprojPath = "mmproj-model-f16.gguf",
        ),
        CatalogModelSpec(
            id = "minicpm-v-4.7-1b",
            titleZh = "MiniCPM-V 4.7 · 1B 轻量版",
            titleEn = "MiniCPM-V 4.7 · 1B Balanced",
            badgeZh = "6–8GB 内存适配",
            badgeEn = "For 6–8GB RAM",
            summaryZh = "最新 4.7 架构，兼顾流畅速度、图文理解与基础单应用操作。",
            summaryEn = "Latest 4.7 architecture; fast text/vision chat and simple 2–3 step actions.",
            minRamGb = 6,
            modelFileName = "MiniCPM-V-4_7-1B-Q4_K_M.gguf",
            altModelFileNames = listOf("MiniCPM-V-4_7-1B-Q4_0.gguf", "MiniCPM-V-4_7-1B-Q5_K_M.gguf"),
            modelSizeBytes = 672_003_680L,
            mmprojFileName = "MiniCPM-V-4_7-1B.mmproj.gguf",
            legacyMmprojSizeBytes = 1_110_117_984L,
            mmprojSizeBytes = 1_110_117_984L,
            modelScopeRepo = "OpenBMB/MiniCPM-V-4.7-1B-gguf",
            huggingFaceRepo = "openbmb/MiniCPM-V-4.7-1B-gguf",
            remoteModelPath = "MiniCPM-V-4_7-1B-Q4_K_M.gguf",
            remoteMmprojPath = "mmproj-model-f16.gguf",
        ),
        CatalogModelSpec(
            id = "minicpm-v-4-4b",
            titleZh = "MiniCPM-V 4 · 4B 操控增强版",
            titleEn = "MiniCPM-V 4 · 4B Agent Pro",
            badgeZh = "12–16GB 操控首选",
            badgeEn = "Best for 12–16GB",
            summaryZh = "4B 参数量显著提升多步跨 App 规划（如发 QQ、记笔记）稳定性，后台切换不易被系统杀进程。",
            summaryEn = "4B parameters deliver much stronger multi-step app control while staying resident in RAM.",
            minRamGb = 10,
            modelFileName = "MiniCPM-V-4-Q4_0.gguf",
            altModelFileNames = listOf("MiniCPM-V-4-Q4_K_M.gguf", "ggml-model-Q4_0.gguf"),
            modelSizeBytes = 2_079_023_456L,
            mmprojFileName = "MiniCPM-V-4-Q4_0.mmproj.gguf",
            legacyMmprojSizeBytes = 958_777_792L,
            mmprojSizeBytes = 958_777_792L,
            modelScopeRepo = "OpenBMB/MiniCPM-V-4-gguf",
            huggingFaceRepo = "openbmb/MiniCPM-V-4-gguf",
            remoteModelPath = "ggml-model-Q4_0.gguf",
            remoteMmprojPath = "mmproj-model-f16.gguf",
        ),
        CatalogModelSpec(
            id = "minicpm-v-4.5-8b",
            titleZh = "MiniCPM-V 4.5 · 8B 旗舰全能版",
            titleEn = "MiniCPM-V 4.5 · 8B Flagship",
            badgeZh = "16GB+ 深度推理",
            badgeEn = "For 16GB+ Flagships",
            summaryZh = "端侧最强 8B 视觉与复杂指令理解力，体积较大，建议 16GB–24GB 大内存手机使用。",
            summaryEn = "Strongest 8B on-device vision and reasoning; large download best for 16–24GB devices.",
            minRamGb = 16,
            modelFileName = "MiniCPM-V-4_5-Q4_0.gguf",
            altModelFileNames = listOf("MiniCPM-V-4_5-Q4_K_M.gguf"),
            modelSizeBytes = 4_773_679_808L,
            mmprojFileName = "MiniCPM-V-4_5.mmproj.gguf",
            legacyMmprojSizeBytes = 1_095_113_184L,
            mmprojSizeBytes = 1_095_113_184L,
            modelScopeRepo = "OpenBMB/MiniCPM-V-4_5-gguf",
            huggingFaceRepo = "openbmb/MiniCPM-V-4_5-gguf",
            remoteModelPath = "MiniCPM-V-4_5-Q4_0.gguf",
            remoteMmprojPath = "mmproj-model-f16.gguf",
        ),
    )

    fun detectHardware(context: Context, modelsDir: File): DeviceHardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val freeBytes = runCatching { StatFs(modelsDir.absolutePath).availableBytes }.getOrDefault(0L)
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: Build.HARDWARE
        } else Build.HARDWARE
        val brand = Build.MANUFACTURER.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val devName = if (Build.MODEL.startsWith(brand, ignoreCase = true)) Build.MODEL else "$brand ${Build.MODEL}"
        return DeviceHardwareProfile(
            deviceName = devName.trim(),
            socName = soc,
            totalRamMb = memInfo.totalMem / (1024L * 1024L),
            availRamMb = memInfo.availMem / (1024L * 1024L),
            freeStorageMb = freeBytes / (1024L * 1024L),
            cpuCores = Runtime.getRuntime().availableProcessors(),
            isArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" },
        )
    }

    /**
     * Chooses the sweet-spot on-device model for [profile]:
     * - 24GB+ RAM & >= 8GB free disk -> 8B Flagship
     * - 10–16GB RAM & >= 4GB free disk -> 4B Agent Pro (4x smarter than 1B, fast & stays alive alongside QQ/WeChat)
     * - 6–8GB RAM & >= 2.2GB free disk -> 1B Balanced
     * - Otherwise -> 0.8B Lite
     */
    fun recommend(profile: DeviceHardwareProfile): CatalogModelSpec {
        val tier = profile.ramTierGb
        val freeMb = profile.freeStorageMb
        return when {
            tier >= 24 && freeMb >= 7500 -> all[3] // 8B
            tier >= 10 && freeMb >= 3800 -> all[2] // 4B
            tier >= 6 && freeMb >= 2200 -> all[1]  // 1B
            else -> all[0]                         // 0.8B
        }
    }

    /** Pairs a main model `.gguf` file with its exact matching `.mmproj.gguf` so 1B/4B/8B never cross-wire projectors. */
    fun matchMmprojForModel(modelFile: File, allFiles: List<File>, configuredMmproj: String = ""): String {
        val mmprojs = allFiles.filter { it.name.contains("mmproj", ignoreCase = true) && it.isFile }
        if (mmprojs.isEmpty()) {
            return configuredMmproj.takeIf { it.isNotBlank() && File(it).isFile }.orEmpty()
        }
        val stem = modelFile.name.removeSuffix(".gguf").removeSuffix(".GGUF")
        // 1. Exact stem match: <stem>.mmproj.gguf
        mmprojs.firstOrNull { it.name.equals("$stem.mmproj.gguf", ignoreCase = true) }
            ?.let { return it.absolutePath }

        // 2. Catalog spec match (handles altModelFileNames + legacy exact-byte-size mmproj-model-f16.gguf)
        val spec = all.firstOrNull { s ->
            modelFile.name.equals(s.modelFileName, ignoreCase = true) ||
                s.altModelFileNames.any { modelFile.name.equals(it, ignoreCase = true) }
        }
        if (spec != null) {
            mmprojs.firstOrNull { it.name.equals(spec.mmprojFileName, ignoreCase = true) }
                ?.let { return it.absolutePath }
            if (spec.legacyMmprojSizeBytes > 0L) {
                mmprojs.firstOrNull { it.length() == spec.legacyMmprojSizeBytes }
                    ?.let { return it.absolutePath }
            }
            return ""
        }

        // 3. Family prefix match for manually imported files
        val lower = stem.lowercase()
        val familyPrefix = when {
            "4_7" in lower || "4.7" in lower -> "minicpm-v-4_7"
            "4_6" in lower || "4.6" in lower -> "minicpm-v-4_6"
            "4_5" in lower || "4.5" in lower -> "minicpm-v-4_5"
            "minicpm-v-4" in lower -> "minicpm-v-4"
            else -> ""
        }
        if (familyPrefix.isNotEmpty()) {
            mmprojs.firstOrNull { m ->
                val ml = m.name.lowercase().replace('.', '_')
                ml.startsWith(familyPrefix.replace('.', '_'))
            }?.let { return it.absolutePath }
        }

        return configuredMmproj.takeIf { it.isNotBlank() && File(it).isFile }
            ?: mmprojs.firstOrNull()?.absolutePath.orEmpty()
    }
}
