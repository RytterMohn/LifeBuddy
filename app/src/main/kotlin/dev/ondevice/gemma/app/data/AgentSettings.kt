package dev.ondevice.gemma.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.json.*
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CloudConfig(val baseUrl: String = "", val model: String = "", val apiKey: String = "")

enum class ModelSource { CLOUD, LOCAL }

data class CloudModelProfile(
    val id: String = UUID.randomUUID().toString().take(8),
    val label: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
) {
    fun displayName(): String = label.trim().ifBlank { model.trim().ifBlank { "Cloud Model" } }
    fun toCloudConfig(): CloudConfig = CloudConfig(baseUrl.trim(), model.trim(), apiKey)
}

data class LocalModelEntry(
    val path: String,
    val name: String,
    val fileName: String,
    val sizeBytes: Long,
    val mmprojPath: String = "",
) {
    val hasVision: Boolean get() = mmprojPath.isNotBlank() && File(mmprojPath).isFile
}

data class ActiveModelSelection(
    val source: ModelSource = ModelSource.CLOUD,
    val cloudProfileId: String = "",
    val localModelPath: String = "",
)

data class LocalModelConfig(
    val enabledForOperate: Boolean = false,
    val modelPath: String = "",
    val mmprojPath: String = "",
    val useVision: Boolean = true,
    val useGpu: Boolean = true,
    /** Screenshot vision for Operate planning; off by default because 1B ViT encoding takes ~45s per step. */
    val operateVision: Boolean = false,
    val contextWindow: Int = 4096,
)

/** API keys are encrypted with a non-exportable Android Keystore key. Never included in backups. */
class AgentSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
    private val alias = "mobile-agent-api-key-v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun encryptSecret(plain: String): String {
        if (plain.isBlank()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decryptSecret(encrypted: String): String {
        if (encrypted.isEmpty()) return ""
        return runCatching {
            val pieces = encrypted.split(":")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(pieces[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(pieces[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun read(): CloudConfig {
        val sel = activeModelSelection()
        if (sel.cloudProfileId.isNotBlank()) {
            readCloudProfiles().find { it.id == sel.cloudProfileId }?.let { return it.toCloudConfig() }
        }
        val encrypted = prefs.getString("key", "").orEmpty()
        val plain = decryptSecret(encrypted)
        return CloudConfig(prefs.getString("url", "").orEmpty(), prefs.getString("model", "").orEmpty(), plain)
    }

    fun save(config: CloudConfig) {
        val value = encryptSecret(config.apiKey)
        check(prefs.edit().putString("url", config.baseUrl.trim()).putString("model", config.model.trim())
            .putString("key", value).commit()) { "保存设置失败" }
    }

    fun readCloudProfiles(): List<CloudModelProfile> {
        val raw = prefs.getString("cloud_profiles", "").orEmpty()
        val parsed = if (raw.isBlank()) emptyList() else runCatching {
            Json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val o = el.jsonObject
                val id = o["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CloudModelProfile(
                    id = id,
                    label = o["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    baseUrl = o["baseUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    model = o["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    apiKey = decryptSecret(prefs.getString("cloud_key_$id", "").orEmpty()),
                )
            }
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) return parsed

        // Seamless migration from single legacy cloud config
        val legacyUrl = prefs.getString("url", "").orEmpty()
        val legacyModel = prefs.getString("model", "").orEmpty()
        val legacyKey = decryptSecret(prefs.getString("key", "").orEmpty())
        return if (legacyUrl.isNotBlank() || legacyModel.isNotBlank()) {
            listOf(CloudModelProfile(id = "default", label = legacyModel.ifBlank { "Cloud" }, baseUrl = legacyUrl, model = legacyModel, apiKey = legacyKey))
        } else emptyList()
    }

    fun saveCloudProfile(profile: CloudModelProfile, select: Boolean = true): CloudModelProfile {
        val cleaned = profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString().take(8) },
            label = profile.label.trim().ifBlank { profile.model.trim() },
            baseUrl = profile.baseUrl.trim(),
            model = profile.model.trim(),
        )
        val existing = readCloudProfiles().filterNot { it.id == cleaned.id }
        val updated = existing + cleaned
        persistCloudProfiles(updated)
        check(prefs.edit().putString("cloud_key_${cleaned.id}", encryptSecret(cleaned.apiKey)).commit()) { "保存云端密钥失败" }
        if (select) {
            save(cleaned.toCloudConfig())
            saveActiveModelSelection(ActiveModelSelection(ModelSource.CLOUD, cloudProfileId = cleaned.id, localModelPath = activeModelSelection().localModelPath))
        }
        return cleaned
    }

    fun deleteCloudProfile(id: String) {
        val remaining = readCloudProfiles().filterNot { it.id == id }
        persistCloudProfiles(remaining)
        prefs.edit().remove("cloud_key_$id").apply()
        val sel = activeModelSelection()
        if (sel.cloudProfileId == id) {
            val nextCloud = remaining.firstOrNull()
            if (nextCloud != null) {
                save(nextCloud.toCloudConfig())
                saveActiveModelSelection(sel.copy(cloudProfileId = nextCloud.id))
            } else {
                save(CloudConfig())
                val firstLocal = listLocalModels().firstOrNull()
                saveActiveModelSelection(
                    if (firstLocal != null) ActiveModelSelection(ModelSource.LOCAL, cloudProfileId = "", localModelPath = firstLocal.path)
                    else ActiveModelSelection(ModelSource.CLOUD, cloudProfileId = "", localModelPath = sel.localModelPath)
                )
            }
        }
    }

    private fun persistCloudProfiles(profiles: List<CloudModelProfile>) {
        val json = JsonArray(profiles.map { p ->
            buildJsonObject {
                put("id", p.id)
                put("label", p.label)
                put("baseUrl", p.baseUrl)
                put("model", p.model)
            }
        }).toString()
        check(prefs.edit().putString("cloud_profiles", json).commit()) { "保存云端模型列表失败" }
    }

    fun allowedPackages(): Set<String> = prefs.getStringSet("allowed", emptySet()).orEmpty().toSet()
    fun saveAllowed(packages: Set<String>) { prefs.edit().putStringSet("allowed", packages).apply() }
    fun restrictApps(): Boolean = prefs.getBoolean("restrict_apps", allowedPackages().isNotEmpty())
    fun saveRestrictApps(value: Boolean) { prefs.edit().putBoolean("restrict_apps", value).apply() }
    fun interactionMode(): String = if (prefs.getString("interaction_mode", "chat") == "operate") "operate" else "chat"
    fun saveInteractionMode(value: String) { require(value in setOf("chat", "operate")); prefs.edit().putString("interaction_mode", value).apply() }
    fun learningEnabled(): Boolean = prefs.getBoolean("task_learning", true)
    fun saveLearningEnabled(value: Boolean) { prefs.edit().putBoolean("task_learning", value).apply() }

    fun modelsDir(): File =
        (appContext.getExternalFilesDir("models") ?: File(appContext.filesDir, "models")).apply { mkdirs() }

    fun listLocalModels(): List<LocalModelEntry> {
        val dirFiles = modelsDir().listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            .orEmpty()
        val configured = readLocalModel()
        val allFiles = buildList {
            addAll(dirFiles)
            if (configured.modelPath.isNotBlank()) {
                val extra = File(configured.modelPath)
                if (extra.isFile && none { it.absolutePath == extra.absolutePath }) add(extra)
            }
            if (configured.mmprojPath.isNotBlank()) {
                val extraMm = File(configured.mmprojPath)
                if (extraMm.isFile && none { it.absolutePath == extraMm.absolutePath }) add(extraMm)
            }
        }
        val configuredMmproj = configured.mmprojPath.takeIf { it.isNotBlank() && File(it).isFile }.orEmpty()

        return allFiles
            .filterNot { it.name.contains("mmproj", ignoreCase = true) }
            .sortedByDescending { it.length() }
            .map { f ->
                val matchedMmproj = LocalModelCatalog.matchMmprojForModel(f, allFiles, configuredMmproj)
                val pretty = f.name
                    .removeSuffix(".gguf")
                    .removeSuffix(".GGUF")
                    .replace("_", ".")
                LocalModelEntry(
                    path = f.absolutePath,
                    name = pretty,
                    fileName = f.name,
                    sizeBytes = f.length(),
                    mmprojPath = matchedMmproj,
                )
            }
    }

    fun activeModelSelection(): ActiveModelSelection {
        val storedSource = prefs.getString("active_model_source", "").orEmpty()
        val storedCloudId = prefs.getString("active_cloud_profile_id", "").orEmpty()
        val storedLocalPath = prefs.getString("active_local_model_path", "").orEmpty()
        val clouds = readCloudProfiles()
        val locals = listLocalModels()

        val resolvedCloudId = storedCloudId.takeIf { id -> clouds.any { it.id == id } }
            ?: clouds.firstOrNull()?.id.orEmpty()
        val resolvedLocalPath = storedLocalPath.takeIf { p -> p.isNotBlank() && File(p).isFile }
            ?: locals.firstOrNull()?.path.orEmpty()

        val source = when (storedSource) {
            ModelSource.LOCAL.name -> ModelSource.LOCAL
            ModelSource.CLOUD.name -> ModelSource.CLOUD
            else -> when {
                resolvedCloudId.isNotBlank() -> ModelSource.CLOUD
                resolvedLocalPath.isNotBlank() -> ModelSource.LOCAL
                else -> ModelSource.CLOUD
            }
        }
        return ActiveModelSelection(source = source, cloudProfileId = resolvedCloudId, localModelPath = resolvedLocalPath)
    }

    fun saveActiveModelSelection(selection: ActiveModelSelection) {
        val edit = prefs.edit()
            .putString("active_model_source", selection.source.name)
            .putString("active_cloud_profile_id", selection.cloudProfileId)
            .putString("active_local_model_path", selection.localModelPath)
            .putBoolean("local_operate_enabled", selection.source == ModelSource.LOCAL)
        if (selection.localModelPath.isNotBlank()) {
            edit.putString("local_model_path", selection.localModelPath)
        }
        edit.apply()
        if (selection.source == ModelSource.CLOUD && selection.cloudProfileId.isNotBlank()) {
            readCloudProfiles().find { it.id == selection.cloudProfileId }?.let { save(it.toCloudConfig()) }
        }
    }

    fun readLocalModel(): LocalModelConfig = LocalModelConfig(
        enabledForOperate = prefs.getBoolean("local_operate_enabled", false),
        modelPath = prefs.getString("local_model_path", "").orEmpty(),
        mmprojPath = prefs.getString("local_mmproj_path", "").orEmpty(),
        useVision = prefs.getBoolean("local_vision_enabled", true),
        useGpu = prefs.getBoolean("local_gpu_enabled", true),
        operateVision = prefs.getBoolean("local_operate_vision", false),
        contextWindow = prefs.getInt("local_ctx", 4096).coerceIn(2048, 8192),
    )

    fun saveLocalModel(config: LocalModelConfig) {
        prefs.edit()
            .putBoolean("local_operate_enabled", config.enabledForOperate)
            .putString("local_model_path", config.modelPath.trim())
            .putString("local_mmproj_path", config.mmprojPath.trim())
            .putBoolean("local_vision_enabled", config.useVision)
            .putBoolean("local_gpu_enabled", config.useGpu)
            .putBoolean("local_operate_vision", config.operateVision)
            .putInt("local_ctx", config.contextWindow.coerceIn(2048, 8192))
            .apply()
    }

    fun discoverLocalModel(): LocalModelConfig {
        val current = readLocalModel()
        val files = modelsDir().listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            .orEmpty()
            .sortedByDescending { it.length() }
        val detectedModel = files.firstOrNull { !it.name.contains("mmproj", ignoreCase = true) }?.absolutePath.orEmpty()
        val selectedPath = prefs.getString("active_local_model_path", "").orEmpty()
            .takeIf { it.isNotBlank() && File(it).isFile }
        val resolvedModelPath = selectedPath
            ?: current.modelPath.takeIf { it.isNotBlank() && File(it).isFile }
            ?: detectedModel
        val resolvedMmprojPath = if (resolvedModelPath.isNotBlank()) {
            LocalModelCatalog.matchMmprojForModel(File(resolvedModelPath), files, current.mmprojPath)
        } else {
            current.mmprojPath.takeIf { it.isNotBlank() && File(it).isFile }.orEmpty()
        }
        return current.copy(
            modelPath = resolvedModelPath,
            mmprojPath = resolvedMmprojPath,
        )
    }
}
