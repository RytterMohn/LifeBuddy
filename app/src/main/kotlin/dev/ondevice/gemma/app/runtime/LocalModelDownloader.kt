package dev.ondevice.gemma.app.runtime

import android.os.StatFs
import android.os.SystemClock
import dev.ondevice.gemma.app.data.CatalogModelSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ModelDownloadState(
    val activeSpecId: String = "",
    val running: Boolean = false,
    val stageZh: String = "",
    val stageEn: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val completedModelPath: String = "",
    val completedMmprojPath: String = "",
    val completedNonce: Long = 0L,
    val error: String = "",
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
}

/**
 * Process-level resumable GGUF + mmproj downloader with ModelScope -> HuggingFace automatic failover.
 * Survives UI sheet dismissals and resumes from `.part` files on network interruption or user pause.
 */
object LocalModelDownloader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private var job: Job? = null
    @Volatile private var activeCall: okhttp3.Call? = null

    private val _state = MutableStateFlow(ModelDownloadState())
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    fun start(spec: CatalogModelSpec, modelsDir: File) {
        if (_state.value.running) return
        modelsDir.mkdirs()

        val existingModel = spec.installedModelFile(modelsDir)
        val existingMmproj = spec.installedMmprojFile(modelsDir)
        if (existingModel != null && existingMmproj != null) {
            _state.value = ModelDownloadState(
                activeSpecId = spec.id,
                running = false,
                downloadedBytes = spec.totalSizeBytes,
                totalBytes = spec.totalSizeBytes,
                completedModelPath = existingModel.absolutePath,
                completedMmprojPath = existingMmproj.absolutePath,
                completedNonce = SystemClock.elapsedRealtime(),
            )
            return
        }

        val modelTarget = existingModel ?: File(modelsDir, spec.modelFileName)
        val mmprojTarget = existingMmproj ?: File(modelsDir, spec.mmprojFileName)
        val modelPartLen = File(modelsDir, "${spec.modelFileName}.part").takeIf { it.isFile }?.length() ?: 0L
        val mmprojPartLen = File(modelsDir, "${spec.mmprojFileName}.part").takeIf { it.isFile }?.length() ?: 0L

        val remainingBytes =
            (if (existingModel != null) 0L else (spec.modelSizeBytes - modelPartLen).coerceAtLeast(0L)) +
                (if (existingMmproj != null) 0L else (spec.mmprojSizeBytes - mmprojPartLen).coerceAtLeast(0L))

        val freeBytes = runCatching { StatFs(modelsDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (freeBytes < remainingBytes + 150L * 1024 * 1024) {
            val needGb = String.format(java.util.Locale.US, "%.2f", remainingBytes / (1024.0 * 1024.0 * 1024.0))
            _state.value = ModelDownloadState(
                activeSpecId = spec.id,
                running = false,
                error = "手机剩余存储空间不足（还需约 $needGb GB）",
            )
            return
        }

        val totalOverall = spec.totalSizeBytes
        val initialDone =
            (if (existingModel != null) spec.modelSizeBytes else modelPartLen) +
                (if (existingMmproj != null) spec.mmprojSizeBytes else mmprojPartLen)

        _state.value = ModelDownloadState(
            activeSpecId = spec.id,
            running = true,
            stageZh = "准备下载…",
            stageEn = "Preparing download…",
            downloadedBytes = initialDone,
            totalBytes = totalOverall,
        )

        job = scope.launch {
            try {
                var baseDone = 0L
                val finalModel = if (existingModel != null) {
                    baseDone += spec.modelSizeBytes
                    existingModel
                } else {
                    downloadWithMirrors(
                        specId = spec.id,
                        urls = spec.modelUrls(),
                        targetFile = modelTarget,
                        expectedBytes = spec.modelSizeBytes,
                        baseCompleted = baseDone,
                        overallTotal = totalOverall,
                        stageZh = "正在下载主模型 (1/2)",
                        stageEn = "Downloading model (1/2)",
                    )
                    baseDone += modelTarget.length()
                    modelTarget
                }

                val finalMmproj = if (existingMmproj != null) {
                    existingMmproj
                } else {
                    downloadWithMirrors(
                        specId = spec.id,
                        urls = spec.mmprojUrls(),
                        targetFile = mmprojTarget,
                        expectedBytes = spec.mmprojSizeBytes,
                        baseCompleted = baseDone,
                        overallTotal = totalOverall,
                        stageZh = "正在下载视觉组件 (2/2)",
                        stageEn = "Downloading vision projector (2/2)",
                    )
                    mmprojTarget
                }

                _state.value = ModelDownloadState(
                    activeSpecId = spec.id,
                    running = false,
                    stageZh = "下载完成",
                    stageEn = "Completed",
                    downloadedBytes = totalOverall,
                    totalBytes = totalOverall,
                    completedModelPath = finalModel.absolutePath,
                    completedMmprojPath = finalMmproj.absolutePath,
                    completedNonce = SystemClock.elapsedRealtime(),
                )
            } catch (_: CancellationException) {
                _state.value = _state.value.copy(
                    running = false,
                    stageZh = "已暂停（可随时继续断点续传）",
                    stageEn = "Paused (resumable)",
                    speedBytesPerSec = 0L,
                )
            } catch (e: Throwable) {
                _state.value = _state.value.copy(
                    running = false,
                    speedBytesPerSec = 0L,
                    error = e.message ?: "下载失败，请检查网络后点击继续",
                )
            } finally {
                activeCall = null
            }
        }
    }

    fun cancel() {
        activeCall?.cancel()
        job?.cancel()
    }

    private suspend fun downloadWithMirrors(
        specId: String,
        urls: List<String>,
        targetFile: File,
        expectedBytes: Long,
        baseCompleted: Long,
        overallTotal: Long,
        stageZh: String,
        stageEn: String,
    ) {
        var lastError: Throwable? = null
        for ((index, url) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            val mirrorNoteZh = if (index == 0) stageZh else "$stageZh · 备用源"
            val mirrorNoteEn = if (index == 0) stageEn else "$stageEn · mirror"
            try {
                downloadSingleFile(
                    specId = specId,
                    url = url,
                    targetFile = targetFile,
                    expectedBytes = expectedBytes,
                    baseCompleted = baseCompleted,
                    overallTotal = overallTotal,
                    stageZh = mirrorNoteZh,
                    stageEn = mirrorNoteEn,
                )
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: IOException("所有镜像源连接失败")
    }

    private suspend fun downloadSingleFile(
        specId: String,
        url: String,
        targetFile: File,
        expectedBytes: Long,
        baseCompleted: Long,
        overallTotal: Long,
        stageZh: String,
        stageEn: String,
    ) {
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var existing = if (partFile.isFile) partFile.length() else 0L
        if (expectedBytes > 0L && existing > expectedBytes) {
            partFile.delete()
            existing = 0L
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "LifeBuddy-Android/0.2")
        if (existing > 0L) {
            reqBuilder.header("Range", "bytes=$existing-")
        }

        val call = client.newCall(reqBuilder.build())
        activeCall = call
        val response = try {
            call.execute()
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw CancellationException()
            throw e
        }

        response.use { resp ->
            if (resp.code == 416) {
                partFile.delete()
                throw IOException("断点范围不匹配，请重试")
            }
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val append = resp.code == 206 && existing > 0L
            val startBytes = if (append) existing else 0L
            val body = resp.body ?: throw IOException("空响应体")

            var written = startBytes
            var windowBytes = 0L
            var lastTick = SystemClock.elapsedRealtime()
            var currentSpeed = 0L

            _state.value = _state.value.copy(
                activeSpecId = specId,
                running = true,
                stageZh = stageZh,
                stageEn = stageEn,
                downloadedBytes = baseCompleted + written,
                totalBytes = overallTotal,
                error = "",
            )

            body.byteStream().use { input ->
                FileOutputStream(partFile, append).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            if (!currentCoroutineContext().isActive) throw CancellationException()
                            throw e
                        }
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        windowBytes += read

                        val now = SystemClock.elapsedRealtime()
                        val dt = now - lastTick
                        if (dt >= 350L) {
                            currentSpeed = (windowBytes * 1000L) / dt
                            windowBytes = 0L
                            lastTick = now
                            _state.value = _state.value.copy(
                                downloadedBytes = (baseCompleted + written).coerceAtMost(overallTotal),
                                totalBytes = overallTotal,
                                speedBytesPerSec = currentSpeed,
                            )
                        }
                    }
                    output.fd.sync()
                }
            }
        }

        // Sanity-check GGUF magic ("GGUF") before atomic commit
        check(partFile.isFile && partFile.length() > 32L * 1024 * 1024) { "下载文件不完整" }
        val magic = ByteArray(4)
        FileInputStream(partFile).use { check(it.read(magic) == 4) }
        check(magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() && magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()) {
            partFile.delete()
            "校验失败：文件不是有效的 GGUF 格式"
        }

        if (targetFile.exists()) targetFile.delete()
        check(partFile.renameTo(targetFile)) { "保存模型文件失败" }
    }
}
