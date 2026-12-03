package dev.ondevice.gemma.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ondevice.gemma.app.data.*
import dev.ondevice.gemma.app.i18n.tr
import dev.ondevice.gemma.app.i18n.systemText
import dev.ondevice.gemma.app.model.CloudPhonePlanner
import dev.ondevice.gemma.app.runtime.LocalModelDownloader
import dev.ondevice.gemma.app.runtime.ModelDownloadState
import dev.ondevice.gemma.llm.NativeLlama
import java.io.File

internal fun formatModelSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
    else -> "$bytes B"
}

private fun formatSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / (1L shl 20).toDouble())
    bytesPerSec >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
    else -> ""
}

/** Gemini-style model switcher: cloud profiles + smart hardware-matched on-device MiniCPM downloader & picker. */
@Composable
internal fun ModelPickerSheet(
    active: ActiveModelSelection,
    cloudProfiles: List<CloudModelProfile>,
    localModels: List<LocalModelEntry>,
    modelsDir: File,
    downloadState: ModelDownloadState,
    enabled: Boolean,
    onSelectCloud: (CloudModelProfile) -> Unit,
    onEditCloud: (CloudModelProfile?) -> Unit,
    onSelectLocal: (LocalModelEntry) -> Unit,
    onDownloadSpec: (CatalogModelSpec) -> Unit,
    onCancelDownload: () -> Unit,
    onImportLocal: () -> Unit,
    onLocalSettings: () -> Unit,
) {
    val context = LocalContext.current
    val nativeReady = remember { NativeLlama.isAvailable() }
    val hardware = remember(modelsDir, localModels.size, downloadState.completedNonce) {
        LocalModelCatalog.detectHardware(context, modelsDir)
    }
    val recommended = remember(hardware) { LocalModelCatalog.recommend(hardware) }
    var showAllCatalog by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxWidth().fillMaxHeight(.86f).verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SheetHeading(
            tr("选择模型", "Choose model"),
            tr("模型与模式可任意组合：聊天或操作都能自由搭配云端或本地离线模型。", "Models and modes combine freely: chat or operate with cloud or offline local models."),
        )

        SectionLabel(tr("本地模型 · 智能机型适配（完全离线）", "On-device models · Smart hardware match (offline)"))
        if (!nativeReady) {
            Text(
                tr("当前安装包未包含 libllama.so，本地模型不可用。", "This build has no libllama.so; local models are unavailable."),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        } else {
            SmartHardwareRecommendCard(
                hardware = hardware,
                spec = recommended,
                modelsDir = modelsDir,
                active = active,
                localModels = localModels,
                downloadState = downloadState,
                enabled = enabled,
                onActivateInstalled = { modelFile ->
                    localModels.find { it.path == modelFile.absolutePath }?.let(onSelectLocal)
                },
                onStartDownload = { onDownloadSpec(recommended) },
                onCancelDownload = onCancelDownload,
            )
        }

        if (localModels.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            SectionLabel(tr("本机已安装的离线模型", "Installed offline models"))
            localModels.forEach { entry ->
                val selected = active.source == ModelSource.LOCAL && active.localModelPath == entry.path
                ModelRow(
                    icon = "phone",
                    title = entry.name,
                    detail = buildString {
                        append(formatModelSize(entry.sizeBytes))
                        append(if (entry.hasVision) tr(" · 支持识图", " · Vision") else tr(" · 纯文本", " · Text only"))
                    },
                    selected = selected,
                    enabled = enabled && nativeReady,
                    onClick = { onSelectLocal(entry) },
                )
            }
        }

        TextButton(
            onClick = { showAllCatalog = !showAllCatalog },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Text(
                if (showAllCatalog) tr("收起全部官方适配档位", "Hide model tiers")
                else tr("查看全部官方 MiniCPM 档位（0.8B / 1B / 4B / 8B）", "Browse all official MiniCPM tiers (0.8B / 1B / 4B / 8B)"),
                fontSize = 12.sp,
                color = Ink,
            )
        }

        if (showAllCatalog && nativeReady) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LocalModelCatalog.all.forEach { spec ->
                    CatalogTierRow(
                        spec = spec,
                        isRecommended = spec.id == recommended.id,
                        modelsDir = modelsDir,
                        active = active,
                        localModels = localModels,
                        downloadState = downloadState,
                        enabled = enabled,
                        onSelectInstalled = { file ->
                            localModels.find { it.path == file.absolutePath }?.let(onSelectLocal)
                        },
                        onDownload = { onDownloadSpec(spec) },
                        onCancel = onCancelDownload,
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onImportLocal, enabled = enabled && !downloadState.running) {
                Glyph("plus", Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("手动导入 GGUF", "Import GGUF file"), fontSize = 12.sp, color = Ink)
            }
            TextButton(onClick = onLocalSettings, enabled = enabled) {
                Text(tr("本地推理设置", "Local settings"), fontSize = 12.sp, color = Muted)
            }
        }

        HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 6.dp))
        SectionLabel(tr("云端模型", "Cloud models"))
        if (cloudProfiles.isEmpty()) {
            Text(
                tr("还没有云端模型，可添加任意 OpenAI 兼容的 API。", "No cloud models yet. Add any OpenAI-compatible API."),
                fontSize = 12.sp,
                color = Muted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
        cloudProfiles.forEach { profile ->
            val selected = active.source == ModelSource.CLOUD && active.cloudProfileId == profile.id
            ModelRow(
                icon = "cloud",
                title = profile.displayName(),
                detail = listOf(profile.model, android.net.Uri.parse(profile.baseUrl).host.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "),
                selected = selected,
                enabled = enabled,
                onClick = { onSelectCloud(profile) },
                trailing = {
                    TextButton(onClick = { onEditCloud(profile) }, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Text(tr("编辑", "Edit"), fontSize = 12.sp, color = Muted)
                    }
                },
            )
        }
        TextButton(onClick = { onEditCloud(null) }, enabled = enabled) {
            Glyph("plus", Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(tr("添加云端模型", "Add cloud model"), fontSize = 13.sp, color = Ink)
        }
    }
}

@Composable
private fun SmartHardwareRecommendCard(
    hardware: DeviceHardwareProfile,
    spec: CatalogModelSpec,
    modelsDir: File,
    active: ActiveModelSelection,
    localModels: List<LocalModelEntry>,
    downloadState: ModelDownloadState,
    enabled: Boolean,
    onActivateInstalled: (File) -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
) {
    val installedModel = spec.installedModelFile(modelsDir)
    val isInstalled = spec.isInstalled(modelsDir) && installedModel != null
    val isSelected = isInstalled && active.source == ModelSource.LOCAL && active.localModelPath == installedModel!!.absolutePath
    val isThisDownloading = downloadState.running && downloadState.activeSpecId == spec.id
    val hasPartial = remember(spec.id, downloadState.running, downloadState.downloadedBytes) {
        File(modelsDir, "${spec.modelFileName}.part").isFile || File(modelsDir, "${spec.mmprojFileName}.part").isFile
    }
    val freeDiskGb = String.format(java.util.Locale.US, "%.0f GB", hardware.freeStorageMb / 1024.0)

    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Soft)
            .border(1.dp, Line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(7.dp).background(Green, CircleShape))
            Text(
                tr(
                    "已识别机型：${hardware.deviceName} · ${hardware.ramTierGb}GB 内存 · 可用空间 $freeDiskGb",
                    "Detected: ${hardware.deviceName} · ${hardware.ramTierGb}GB RAM · $freeDiskGb free",
                ),
                fontSize = 11.sp,
                color = Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            tr("智能推荐：${spec.titleZh}", "Recommended: ${spec.titleEn}"),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = Ink,
        )
        Text(
            tr(spec.summaryZh, spec.summaryEn),
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = Muted,
        )

        if (isThisDownloading) {
            LinearProgressIndicator(
                progress = { downloadState.progress },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                color = Green,
                trackColor = Line,
            )
            val pct = (downloadState.progress * 100).toInt()
            val speed = formatSpeed(downloadState.speedBytesPerSec)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    buildString {
                        append(tr(downloadState.stageZh, downloadState.stageEn))
                        append(" · $pct% (${formatModelSize(downloadState.downloadedBytes)} / ${formatModelSize(downloadState.totalBytes)})")
                        if (speed.isNotBlank()) append(" · $speed")
                    },
                    fontSize = 11.sp,
                    color = Ink,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = onCancelDownload, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text(tr("暂停", "Pause"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        } else {
            if (downloadState.activeSpecId == spec.id && downloadState.error.isNotBlank()) {
                Text(downloadState.error, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
            when {
                isSelected -> Text(
                    tr("✓ 当前正在使用该最佳适配模型", "✓ Currently active on this device"),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Green,
                )
                isInstalled -> Button(
                    onClick = { onActivateInstalled(installedModel!!) },
                    enabled = enabled && !downloadState.running && localModels.any { it.path == installedModel!!.absolutePath },
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                ) {
                    Text(tr("切换到此推荐模型", "Switch to recommended model"), fontSize = 13.sp)
                }
                else -> Button(
                    onClick = onStartDownload,
                    enabled = enabled && !downloadState.running,
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                ) {
                    Text(
                        if (hasPartial) tr("继续断点下载（共 ${formatModelSize(spec.totalSizeBytes)}）", "Resume download (${formatModelSize(spec.totalSizeBytes)})")
                        else tr("一键下载最佳适配模型（${formatModelSize(spec.totalSizeBytes)}）", "Download recommended (${formatModelSize(spec.totalSizeBytes)})"),
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogTierRow(
    spec: CatalogModelSpec,
    isRecommended: Boolean,
    modelsDir: File,
    active: ActiveModelSelection,
    localModels: List<LocalModelEntry>,
    downloadState: ModelDownloadState,
    enabled: Boolean,
    onSelectInstalled: (File) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    val installedFile = spec.installedModelFile(modelsDir)
    val isInstalled = spec.isInstalled(modelsDir) && installedFile != null
    val isSelected = isInstalled && active.source == ModelSource.LOCAL && active.localModelPath == installedFile!!.absolutePath
    val isThisDownloading = downloadState.running && downloadState.activeSpecId == spec.id

    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, if (isSelected) Ink else Line, RoundedCornerShape(14.dp))
            .background(Color.White)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr(spec.titleZh, spec.titleEn), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    if (isRecommended) {
                        Text(
                            tr("推荐", "Best fit"),
                            fontSize = 10.sp,
                            color = Green,
                            modifier = Modifier.clip(CircleShape).background(Soft).padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    "${tr(spec.badgeZh, spec.badgeEn)} · ${formatModelSize(spec.totalSizeBytes)}",
                    fontSize = 11.sp,
                    color = Muted,
                )
            }
            when {
                isThisDownloading -> TextButton(onClick = onCancel) {
                    Text("${(downloadState.progress * 100).toInt()}% · ${tr("暂停", "Pause")}", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
                isSelected -> Text(tr("使用中", "Active"), fontSize = 12.sp, color = Green, fontWeight = FontWeight.Medium)
                isInstalled -> TextButton(onClick = { onSelectInstalled(installedFile!!) }, enabled = enabled && !downloadState.running) {
                    Text(tr("启用", "Use"), fontSize = 12.sp, color = Ink)
                }
                else -> OutlinedButton(
                    onClick = onDownload,
                    enabled = enabled && !downloadState.running,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(tr("下载", "Download"), fontSize = 12.sp)
                }
            }
        }
        if (isThisDownloading) {
            LinearProgressIndicator(
                progress = { downloadState.progress },
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                color = Green,
                trackColor = Line,
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Muted, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
}

@Composable
private fun ModelRow(
    icon: String,
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (selected) Soft else Color.White)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Glyph(icon, Modifier.size(20.dp), if (enabled) Ink else Muted)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (enabled) Ink else Muted)
            if (detail.isNotBlank()) Text(detail, fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
        if (selected) Box(Modifier.size(22.dp).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
            Glyph("check", Modifier.size(14.dp), Color.White)
        }
    }
}

/** Add or edit one OpenAI-compatible cloud model profile. */
@Composable
internal fun CloudProfileEditor(
    initial: CloudModelProfile?,
    enabled: Boolean,
    onSave: (CloudModelProfile) -> Unit,
    onDelete: (CloudModelProfile) -> Unit,
    onCancel: () -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial ?: CloudModelProfile()) }
    var notice by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SheetHeading(
            if (initial == null) tr("添加云端模型", "Add cloud model") else tr("编辑云端模型", "Edit cloud model"),
            tr("兼容 Chat Completions 与 function tools。Key 使用 Android Keystore 加密保存在本机。", "Chat Completions + function tools compatible. Keys are encrypted with Android Keystore."),
        )
        OutlinedTextField(draft.label, { draft = draft.copy(label = it) }, label = { Text(tr("显示名称（可选）", "Display name (optional)")) },
            placeholder = { Text("DeepSeek / GPT / Gemini…") }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), singleLine = true, enabled = enabled)
        OutlinedTextField(draft.baseUrl, { draft = draft.copy(baseUrl = it) }, label = { Text(tr("HTTPS API 基础地址", "HTTPS API base URL")) },
            placeholder = { Text("https://…/v1") }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), singleLine = true, enabled = enabled)
        OutlinedTextField(draft.model, { draft = draft.copy(model = it) }, label = { Text(tr("模型名称", "Model name")) },
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), singleLine = true, enabled = enabled)
        OutlinedTextField(draft.apiKey, { draft = draft.copy(apiKey = it) }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), singleLine = true, enabled = enabled)
        if (notice.isNotEmpty()) Text(systemText(notice), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        Button(
            onClick = {
                runCatching { CloudPhonePlanner.validate(draft.toCloudConfig()) }
                    .onSuccess { onSave(draft) }
                    .onFailure { notice = it.message ?: tr("配置无效", "Invalid configuration") }
            },
            enabled = enabled, modifier = Modifier.fillMaxWidth().height(48.dp),
        ) { Text(tr("保存并使用", "Save and use")) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onCancel) { Text(tr("返回", "Back"), color = Muted) }
            if (initial != null) TextButton(onClick = { onDelete(initial) }, enabled = enabled) {
                Text(tr("删除此模型", "Delete model"), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
