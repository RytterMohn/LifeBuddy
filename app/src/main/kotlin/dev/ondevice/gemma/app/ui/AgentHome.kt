package dev.ondevice.gemma.app.ui

import dev.ondevice.gemma.app.i18n.tr
import dev.ondevice.gemma.app.i18n.systemText
import dev.ondevice.gemma.app.i18n.AppLanguage
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ondevice.gemma.app.data.AgentSettings
import dev.ondevice.gemma.app.data.AppCatalog
import dev.ondevice.gemma.app.data.CloudConfig
import dev.ondevice.gemma.app.data.ConversationKind
import dev.ondevice.gemma.app.data.LocalModelConfig
import dev.ondevice.gemma.app.data.ActiveModelSelection
import dev.ondevice.gemma.app.data.CloudModelProfile
import dev.ondevice.gemma.app.data.LocalModelEntry
import dev.ondevice.gemma.app.data.ModelSource
import dev.ondevice.gemma.app.model.CloudPhonePlanner
import dev.ondevice.gemma.app.runtime.LocalModelDownloader
import dev.ondevice.gemma.app.runtime.LocalModelRuntime
import dev.ondevice.gemma.app.runtime.PhoneController
import dev.ondevice.gemma.llm.NativeLlama
import dev.ondevice.gemma.phone.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentHome(chatViewModel: ChatViewModel, returnTaskId: String = "", onTaskShown: () -> Unit = {}) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val settings = remember { AgentSettings(context) }
    val connected by PhoneController.connected.collectAsState()
    val run by PhoneController.run.collectAsState()
    val localBusy by chatViewModel.busy.collectAsState()
    val downloadState by LocalModelDownloader.state.collectAsState()
    val running = run.status in setOf(RunStatus.RUNNING, RunStatus.WAITING_APPROVAL)
    val hostView = LocalView.current
    DisposableEffect(running, localBusy, downloadState.running) {
        hostView.keepScreenOn = running || localBusy || downloadState.running
        onDispose { hostView.keepScreenOn = false }
    }
    val history = chatViewModel.history
    val conversations by history.conversations.collectAsState()
    val chatId by chatViewModel.conversationId.collectAsState()
    val initial = remember { history.conversations.value.find { it.id == history.selectedId } }
    var mode by rememberSaveable { mutableStateOf(if (initial != null) { if (ConversationKind.isChat(initial.kind)) "chat" else "operate" } else settings.interactionMode()) }
    var activeModel by remember {
        mutableStateOf(settings.activeModelSelection().let { sel ->
            when {
                initial?.kind == ConversationKind.LOCAL && sel.localModelPath.isNotBlank() -> sel.copy(source = ModelSource.LOCAL)
                initial?.kind == ConversationKind.CLOUD && sel.cloudProfileId.isNotBlank() -> sel.copy(source = ModelSource.CLOUD)
                else -> sel
            }.also { settings.saveActiveModelSelection(it) }
        })
    }
    var cloudProfiles by remember { mutableStateOf(settings.readCloudProfiles()) }
    var localModels by remember { mutableStateOf(settings.listLocalModels()) }
    var editingProfile by remember { mutableStateOf<CloudModelProfile?>(null) }
    val chatUseCloud = activeModel.source == ModelSource.CLOUD
    val useLocalModel = activeModel.source == ModelSource.LOCAL
    var viewedRunId by rememberSaveable { mutableStateOf(initial?.takeUnless { ConversationKind.isChat(it.kind) }?.id.orEmpty()) }
    var goal by rememberSaveable { mutableStateOf("") }
    var showRun by rememberSaveable { mutableStateOf(viewedRunId.isNotBlank()) }
    var error by remember { mutableStateOf("") }
    var sheet by remember { mutableStateOf<String?>(null) }
    var disclosure by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(settings.allowedPackages()) }
    var restrictApps by remember { mutableStateOf(settings.restrictApps()) }
    var config by remember { mutableStateOf(settings.read()) }
    var localConfig by remember { mutableStateOf(settings.discoverLocalModel()) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf(AppCatalog.list(context)) }
    val selectedHistoryId = if (mode == "chat") chatId else if (showRun) viewedRunId else ""
    val selectedTitle = conversations.find { it.id == selectedHistoryId }?.title
    val viewedRun = if (viewedRunId == run.id || viewedRunId.isBlank()) run else remember(viewedRunId, conversations) { history.load(viewedRunId)?.run ?: PhoneRun() }
    val awaitingReply = showRun && viewedRun.canContinueWithReply()
    LaunchedEffect(returnTaskId) {
        if (returnTaskId.isNotBlank()) {
            history.load(returnTaskId)?.run?.let {
                showRun = true; viewedRunId = it.id; history.selectedId = it.id; mode = "operate"; sheet = null
            }
            onTaskShown()
        }
    }
    LaunchedEffect(run.id, running) {
        if (running) { showRun = true; viewedRunId = run.id; history.selectedId = run.id; mode = "operate" }
    }
    fun refreshModelLists() {
        cloudProfiles = settings.readCloudProfiles()
        localModels = settings.listLocalModels()
        activeModel = settings.activeModelSelection()
        config = settings.read()
        localConfig = settings.discoverLocalModel()
    }
    fun applyModel(selection: ActiveModelSelection) {
        if (running || localBusy) return
        settings.saveActiveModelSelection(selection)
        if (selection.source == ModelSource.LOCAL) {
            localModels.find { it.path == selection.localModelPath }?.let { entry ->
                val current = settings.readLocalModel()
                settings.saveLocalModel(current.copy(
                    enabledForOperate = true,
                    modelPath = entry.path,
                    mmprojPath = entry.mmprojPath.ifBlank { current.mmprojPath },
                ))
            }
        }
        refreshModelLists()
        chatViewModel.selectCloud(selection.source == ModelSource.CLOUD)
        chatViewModel.refreshActiveModel()
        error = ""
    }
    val modelLabel = when (activeModel.source) {
        ModelSource.CLOUD -> cloudProfiles.find { it.id == activeModel.cloudProfileId }?.displayName() ?: tr("添加模型", "Add model")
        ModelSource.LOCAL -> localModels.find { it.path == activeModel.localModelPath }?.name ?: tr("下载本地模型", "Get local model")
    }
    var handledDownloadNonce by rememberSaveable { mutableLongStateOf(downloadState.completedNonce) }
    LaunchedEffect(downloadState.completedNonce) {
        if (downloadState.completedNonce > 0L && downloadState.completedNonce != handledDownloadNonce && downloadState.completedModelPath.isNotBlank()) {
            handledDownloadNonce = downloadState.completedNonce
            val cur = settings.readLocalModel()
            settings.saveLocalModel(
                cur.copy(
                    enabledForOperate = true,
                    modelPath = downloadState.completedModelPath,
                    mmprojPath = downloadState.completedMmprojPath.ifBlank { cur.mmprojPath },
                    useVision = true,
                )
            )
            refreshModelLists()
            applyModel(activeModel.copy(source = ModelSource.LOCAL, localModelPath = downloadState.completedModelPath))
            val fname = File(downloadState.completedModelPath).name.removeSuffix(".gguf")
            android.widget.Toast.makeText(context, tr("已下载并切换到 $fname", "Downloaded and switched to $fname"), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    var importingModel by remember { mutableStateOf(false) }
    val importModelLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importingModel = true
        android.widget.Toast.makeText(context, tr("正在导入模型文件，请稍候…", "Importing model file…"), android.widget.Toast.LENGTH_SHORT).show()
        scope.launch {
            val imported = importGgufToModelsDir(context, uri, settings.modelsDir(), "model.gguf")
            importingModel = false
            refreshModelLists()
            if (imported == null) {
                android.widget.Toast.makeText(context, tr("导入失败，请确认文件可读且空间充足", "Import failed; check file access and free space"), android.widget.Toast.LENGTH_LONG).show()
            } else if (imported.name.contains("mmproj", ignoreCase = true)) {
                settings.saveLocalModel(settings.readLocalModel().copy(mmprojPath = imported.absolutePath, useVision = true))
                refreshModelLists(); chatViewModel.refreshLocalConfig()
                android.widget.Toast.makeText(context, tr("已导入视觉投影 ${imported.name}", "Imported vision projector ${imported.name}"), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                applyModel(activeModel.copy(source = ModelSource.LOCAL, localModelPath = imported.absolutePath))
                android.widget.Toast.makeText(context, tr("已导入并切换到 ${imported.name}", "Imported and switched to ${imported.name}"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    fun startOperation() {
        error = ""
        if (!connected) { disclosure = true; return }
        val activeLocal = settings.discoverLocalModel()
        localConfig = activeLocal
        if (useLocalModel) {
            if (!NativeLlama.isAvailable()) { error = tr("当前安装包未内置本地推理库 libllama.so", "Native llama library is not bundled in this APK"); sheet = "model"; return }
            if (activeLocal.modelPath.isBlank() || !java.io.File(activeLocal.modelPath).isFile) { error = tr("请先选择或导入本地 GGUF 模型", "Select or import a local GGUF model first"); sheet = "model"; return }
        } else if (runCatching { CloudPhonePlanner.validate(config) }.isFailure) { error = tr("请先选择或添加云端模型", "Select or add a cloud model first"); sheet = "model"; return }
        keyboard?.hide()
        runCatching {
            apps=AppCatalog.list(context)
            PhoneController.start(context, goal.trim(), apps.filter { !restrictApps || it.first in selected }.toMap(), true,
                conversation = viewedRun.takeIf { showRun && it.canAcceptTurn() })
        }.onSuccess { showRun = true; viewedRunId = PhoneController.run.value.id; goal = ""; sheet = null }
            .onFailure { error = it.message ?: tr("无法开始任务") }
    }
    fun newChat() {
        if (running || localBusy) return
        showRun = false; goal = ""; error = ""; viewedRunId = ""
        chatViewModel.selectCloud(chatUseCloud); chatViewModel.clear()
        history.selectedId = ""
        scope.launch { drawer.close() }
    }
    fun selectMode(next: String) {
        if (running || localBusy || next == mode) return
        mode = next; settings.saveInteractionMode(next); sheet = null; error = ""
        if (next == "chat") chatViewModel.selectCloud(chatUseCloud)
    }
    ModalNavigationDrawer(drawerState=drawer,gesturesEnabled=!running,drawerContent={
        HistoryDrawer(history, selectedHistoryId, running || localBusy,
            onOpen={ entry ->
                if (!running && !localBusy) {
                    mode = if (ConversationKind.isChat(entry.kind)) "chat" else "operate"
                    error = ""; goal = ""
                    if (ConversationKind.isChat(entry.kind)) {
                        val wantCloud = entry.kind != ConversationKind.LOCAL
                        if (wantCloud != chatUseCloud) {
                            val target = activeModel.copy(source = if (wantCloud) ModelSource.CLOUD else ModelSource.LOCAL)
                            settings.saveActiveModelSelection(target); activeModel = settings.activeModelSelection()
                            config = settings.read(); localConfig = settings.discoverLocalModel()
                        }
                        chatViewModel.openConversation(entry.id); showRun = false
                    }
                    else { viewedRunId = entry.id; showRun = true; history.selectedId = entry.id }
                    keyboard?.hide(); scope.launch { drawer.close() }
                }
            }, onNew={newChat()}, onClose={scope.launch { drawer.close() }},
            onSettings={scope.launch { drawer.close() }; sheet="settings"},
            onDelete={ id ->
                history.delete(id); PhoneController.forgetDeletedRun(id)
                if (chatId == id) chatViewModel.clear()
                if (viewedRunId == id) { viewedRunId=""; showRun=false; history.selectedId="" }
                if (selectedHistoryId != id) history.selectedId=selectedHistoryId
            })
    }) {
        Column(Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().height(58.dp).padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                GlyphButton("menu",tr("打开侧边栏"),{scope.launch { drawer.open() }})
                Row(Modifier.weight(1f).padding(8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
                    Text(selectedTitle ?: "LifeBuddy",modifier=Modifier.weight(1f,fill=false),maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=17.sp,fontWeight=FontWeight.SemiBold)
                }
                GlyphButton("new",tr("新对话"),{newChat()},!running && !localBusy)
            }
            if (downloadState.running && sheet != "model") {
                Row(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 4.dp)
                        .clip(CircleShape)
                        .background(Soft)
                        .clickable { refreshModelLists(); sheet = "model" }
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(6.dp).background(Green, CircleShape))
                    Text(
                        tr(
                            "${downloadState.stageZh} · ${(downloadState.progress * 100).toInt()}%",
                            "${downloadState.stageEn} · ${(downloadState.progress * 100).toInt()}%",
                        ),
                        fontSize = 11.sp,
                        color = Ink,
                    )
                }
            }
            if (mode == "chat") Box(Modifier.weight(1f)) {
                ChatScreen(
                    viewModel = chatViewModel,
                    useCloud = chatUseCloud,
                    modelLabel = modelLabel,
                    onPickModel = { refreshModelLists(); sheet = "model" },
                    onSelectMode = { selectMode(it) },
                    onSettings = { sheet = "settings" },
                )
            }
            else {
                Row(Modifier.align(Alignment.CenterHorizontally).clip(CircleShape).clickable { if(!connected) disclosure=true else sheet="settings" }
                    .padding(horizontal=12.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(5.dp).background(if(connected) Green else Color(0xFFC58B36),CircleShape))
                    Text(if(!connected) tr("连接手机，开始操作") else if (useLocalModel) tr("操作 · 本地离线 · $modelLabel", "Operate · Offline · $modelLabel") else tr("操作 · 云端 · $modelLabel", "Operate · Cloud · $modelLabel"),fontSize=11.sp,color=Muted,maxLines=1,overflow=TextOverflow.Ellipsis)
                }
                if(showRun && viewedRun.id.isNotBlank()) key(viewedRun.id) { TaskConversation(viewedRun,Modifier.weight(1f)) }
                else OperationWelcome(Modifier.weight(1f)) { goal = it; error = "" }
                if(error.isNotBlank()) Text(systemText(error),Modifier.padding(horizontal=24.dp,vertical=6.dp),color=MaterialTheme.colorScheme.error,fontSize=12.sp)
                Composer(
                    value = goal,
                    onChange = { goal = it.take(2000) },
                    placeholder = if (awaitingReply) tr("回复助手的问题，继续任务…") else if (showRun) tr("继续这段对话…") else tr("一句话，告诉我你想做什么…"),
                    modelLabel = modelLabel,
                    isLocalModel = useLocalModel,
                    onPickModel = { refreshModelLists(); sheet = "model" },
                    activeMode = "operate",
                    onSelectMode = { selectMode(it) },
                    onSend = { startOperation() },
                    enabled = !running && goal.isNotBlank(),
                    busy = running,
                    onStop = PhoneController::stop,
                )
                Text(if (useLocalModel) tr("本地离线模式：所有界面文本与截屏仅在手机本地推理，不上传云端。", "Offline local mode: screen text and screenshots stay on this device.")
                    else tr("发送后由助手操作${if (restrictApps) "所选" else "可用"}应用；可见文字会发送给模型。消息按指令直接发送，可随时暂停。", "The assistant operates ${if (restrictApps) "selected" else "available"} apps. Visible text goes to your model. Requested messages send directly; pause anytime."),fontSize=10.sp,lineHeight=15.sp,color=Muted,
                    modifier=Modifier.padding(horizontal=24.dp).align(Alignment.CenterHorizontally).padding(bottom=9.dp))
            }
        }
    }
    if(sheet != null) ModalBottomSheet(onDismissRequest={sheet=null},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        containerColor=Color.White,dragHandle={BottomSheetDefaults.DragHandle(color=Line)}) {
        when(sheet) {
            "model" -> ModelPickerSheet(
                active = activeModel,
                cloudProfiles = cloudProfiles,
                localModels = localModels,
                modelsDir = settings.modelsDir(),
                downloadState = downloadState,
                enabled = !running && !localBusy && !importingModel,
                onSelectCloud = { profile -> applyModel(activeModel.copy(source = ModelSource.CLOUD, cloudProfileId = profile.id)); sheet = null },
                onEditCloud = { profile -> editingProfile = profile; sheet = "cloudEdit" },
                onSelectLocal = { entry -> applyModel(activeModel.copy(source = ModelSource.LOCAL, localModelPath = entry.path)); sheet = null },
                onDownloadSpec = { spec -> LocalModelDownloader.start(spec, settings.modelsDir()) },
                onCancelDownload = { LocalModelDownloader.cancel() },
                onImportLocal = { importModelLauncher.launch(arrayOf("*/*")) },
                onLocalSettings = { sheet = "settings" },
            )
            "cloudEdit" -> CloudProfileEditor(
                initial = editingProfile,
                enabled = !running && !localBusy,
                onSave = { profile ->
                    val saved = settings.saveCloudProfile(profile, select = true)
                    refreshModelLists()
                    applyModel(activeModel.copy(source = ModelSource.CLOUD, cloudProfileId = saved.id))
                    editingProfile = null; sheet = null
                },
                onDelete = { profile ->
                    settings.deleteCloudProfile(profile.id)
                    refreshModelLists()
                    applyModel(settings.activeModelSelection())
                    editingProfile = null; sheet = "model"
                },
                onCancel = { editingProfile = null; sheet = "model" },
            )
            "settings" -> SettingsPanel(localConfig,settings.modelsDir().absolutePath,!running && !localBusy,connected,selected.size,restrictApps,
                onModels={ refreshModelLists(); sheet="model" },
                onSaveLocal={new -> settings.saveLocalModel(new.copy(enabledForOperate = useLocalModel));localConfig=settings.discoverLocalModel();refreshModelLists();chatViewModel.refreshLocalConfig()},
                onScanLocal={val found=settings.discoverLocalModel();settings.saveLocalModel(found);refreshModelLists();chatViewModel.refreshLocalConfig();found},
                onApps={apps=AppCatalog.list(context);sheet="apps"},onConnect={sheet=null;disclosure=true},
                onHistory={sheet=null;scope.launch { drawer.open() }},onMemory={sheet="memory"},onTools={sheet="tools"},
                onRestrict={restrictApps=it;settings.saveRestrictApps(it)},onLearning={sheet="learning"},onExtensions={sheet="extensions"})
            "extensions" -> ExtensionsPanel(!running && !localBusy)
            "memory" -> MemoryPanel(!running && !localBusy)
            "learning" -> LearningPanel(!running && !localBusy) { id ->
                val source = history.load(id)
                if (source?.run != null) { mode="operate";viewedRunId=id;showRun=true;history.selectedId=id;sheet=null;error="" }
                else android.widget.Toast.makeText(context,tr("来源任务已删除，学习记录仍可单独管理"),android.widget.Toast.LENGTH_SHORT).show()
            }
            "tools" -> ToolsPanel()
            "apps" -> AppPicker(apps,selected,!running,onChange={selected=it;settings.saveAllowed(it)},onDone={sheet="settings"})
        }
    }
    if(disclosure) AlertDialog(onDismissRequest={disclosure=false},title={Text(tr("连接你的手机"))},
        text={Text(tr("操作模式根据你的目标读取可用 App 的可见界面，并自动执行打开、点击、输入和滚动。页面文字和任务步骤会发送给你配置的模型服务。消息核对对象和正文后直接发送，无需再次确认；可随时暂停或停止。应用范围可在设置中限制。"))},
        confirmButton={TextButton(onClick={disclosure=false;context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))}) {Text(tr("前往系统设置"))}},
        dismissButton={TextButton(onClick={disclosure=false}) {Text(tr("稍后"))}})
}

@Composable
private fun OperationWelcome(modifier: Modifier,onExample: (String) -> Unit) {
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=24.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f).heightIn(min=32.dp))
        AgentMark(56)
        Spacer(Modifier.height(22.dp))
        Text(tr("你说目标，我来操作"),fontSize=25.sp,fontWeight=FontWeight.SemiBold)
        Text(tr("自动选择应用、拆解步骤并检查结果。"),Modifier.padding(top=10.dp),fontSize=13.sp,color=Muted)
        Spacer(Modifier.height(30.dp))
        Suggestion("chat",tr("帮我准备一条消息"),tr("例如：用 QQ 告诉小王，我会晚到十分钟"),{onExample(tr("用 QQ 给小王准备一条“我会晚到十分钟”的消息，先不要发送。"))})
        Spacer(Modifier.height(10.dp))
        Suggestion("new",tr("帮我记下来"),tr("创建一条备忘录并检查结果"),{onExample(tr("打开备忘录，新建一条内容为“LifeBuddy 测试”的笔记，保存并检查结果。"))})
        Spacer(Modifier.weight(1f).heightIn(min=28.dp))
    }
}

@Composable
private fun Suggestion(icon: String,title: String,detail: String,onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().border(1.dp,Line,RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).clickable(onClick=onClick)
        .padding(horizontal=16.dp,vertical=14.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
        Glyph(icon,color=Muted)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,fontSize=14.sp,fontWeight=FontWeight.Medium)
            Text(detail,fontSize=11.sp,color=Muted)
        }
        Glyph("right",Modifier.size(16.dp),Muted)
    }
}

@Composable
private fun SettingsPanel(localConfig: LocalModelConfig,modelsDirPath: String,enabled: Boolean,connected: Boolean,appCount: Int,restrictApps: Boolean,
    onModels: () -> Unit,onSaveLocal: (LocalModelConfig) -> Unit,onScanLocal: () -> LocalModelConfig,onApps: () -> Unit,onConnect: () -> Unit,onHistory: () -> Unit,onMemory: () -> Unit,onTools: () -> Unit,onRestrict: (Boolean) -> Unit,onLearning: () -> Unit,onExtensions: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var localDraft by remember(localConfig) { mutableStateOf(localConfig) }
    var localNotice by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    val nativeReady = remember { NativeLlama.isAvailable() }

    val pickModelLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        localNotice = tr("正在导入主模型 GGUF，请稍候…", "Importing model GGUF, please wait…")
        scope.launch {
            val imported = importGgufToModelsDir(context, uri, File(modelsDirPath), "model.gguf")
            importing = false
            if (imported != null) {
                val next = localDraft.copy(modelPath = imported.absolutePath)
                localDraft = next
                onSaveLocal(next)
                localNotice = tr("已导入主模型：${imported.name}", "Imported model: ${imported.name}")
            } else {
                localNotice = tr("导入失败，请确认文件可读且空间充足", "Import failed; check file access and free space")
            }
        }
    }
    val pickMmprojLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        localNotice = tr("正在导入视觉投影 mmproj，请稍候…", "Importing mmproj GGUF, please wait…")
        scope.launch {
            val imported = importGgufToModelsDir(context, uri, File(modelsDirPath), "mmproj-model.gguf")
            importing = false
            if (imported != null) {
                val next = localDraft.copy(mmprojPath = imported.absolutePath, useVision = true)
                localDraft = next
                onSaveLocal(next)
                localNotice = tr("已导入视觉投影：${imported.name}", "Imported mmproj: ${imported.name}")
            } else {
                localNotice = tr("导入失败，请确认文件可读且空间充足", "Import failed; check file access and free space")
            }
        }
    }
    Column(Modifier.fillMaxWidth().fillMaxHeight(.88f).verticalScroll(rememberScrollState()).padding(horizontal=24.dp).padding(bottom=24.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        SheetHeading(tr("设置"),tr("把模型和手机连接起来。"))
        Text(tr("界面语言", "App language"), fontSize=14.sp, fontWeight=FontWeight.SemiBold)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf("system" to tr("跟随系统", "System"), "zh" to "中文", "en" to "English").forEach { (id, label) ->
                FilterChip(AppLanguage.selection == id, { AppLanguage.select(context, id) }, label = { Text(label) })
            }
        }
        OptionRow("plus",tr("扩展中心", "Extensions"),tr("导入技能包，连接 MCP 工具服务。", "Import skills and connect MCP tool services."),onClick=onExtensions)
        HorizontalDivider(color=Line)
        OptionRow("cloud",tr("模型管理", "Models"),tr("添加多个云端模型、切换本地 GGUF 模型。也可在输入框右侧直接切换。", "Add cloud models and switch local GGUF models. Also available from the composer."),onClick=onModels)
        HorizontalDivider(color=Line)
        Text(tr("本地推理（MiniCPM-V）", "Local inference (MiniCPM-V)"),fontSize=14.sp,fontWeight=FontWeight.SemiBold)
        Text(
            if (nativeReady) tr("原生多模态引擎 libllama.so 已就绪（支持 GGUF + mmproj 视觉）。", "Native multimodal engine libllama.so is ready (GGUF + mmproj vision).")
            else tr("当前安装包未包含 libllama.so，请使用含 NDK 原生库构建的 APK。", "libllama.so is not bundled in this APK."),
            fontSize=12.sp, lineHeight=18.sp, color=if (nativeReady) Green else MaterialTheme.colorScheme.error,
        )
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("操作时使用截屏视觉", "Screenshot vision while operating"),fontSize=14.sp)
                Text(tr("让本地模型看图标；每步约多 40–60 秒，默认关闭。聊天识图不受影响", "Lets the local model see icons; adds ~40–60s per step, off by default. Chat image Q&A is unaffected"),fontSize=12.sp,color=Muted)
            }
            Switch(localDraft.operateVision, onCheckedChange={ val next = localDraft.copy(operateVision = it); localDraft = next; onSaveLocal(next) }, enabled=enabled && !importing)
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("Vulkan GPU 硬件加速", "Vulkan GPU acceleration"),fontSize=14.sp)
                Text(tr("利用手机 GPU 加速 MiniCPM-V 视觉与推理，不支持时自动回退 CPU", "Accelerates MiniCPM-V vision and LLM on mobile GPU; auto-falls back to CPU"),fontSize=12.sp,color=Muted)
            }
            Switch(localDraft.useGpu, onCheckedChange={ val next = localDraft.copy(useGpu = it); localDraft = next; onSaveLocal(next) }, enabled=enabled && !importing)
        }
        OutlinedTextField(localDraft.modelPath,{localDraft=localDraft.copy(modelPath=it)},label={Text(tr("主模型 GGUF 路径", "Model GGUF path"))},
            placeholder={Text("$modelsDirPath/MiniCPM-V-4_7-1B-Q4_K_M.gguf")},modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp),singleLine=true,enabled=enabled && !importing)
        OutlinedTextField(localDraft.mmprojPath,{localDraft=localDraft.copy(mmprojPath=it)},label={Text(tr("视觉投影 mmproj GGUF 路径（可选）", "Vision mmproj GGUF path (optional)"))},
            placeholder={Text("$modelsDirPath/mmproj-model-f16.gguf")},modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp),singleLine=true,enabled=enabled && !importing)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick={ pickModelLauncher.launch(arrayOf("*/*")) }, enabled=enabled && !importing, modifier=Modifier.weight(1f).height(42.dp)) {
                Text(tr("导入主模型 GGUF", "Import Model"), fontSize=11.sp)
            }
            OutlinedButton(onClick={ pickMmprojLauncher.launch(arrayOf("*/*")) }, enabled=enabled && !importing, modifier=Modifier.weight(1f).height(42.dp)) {
                Text(tr("导入 mmproj", "Import mmproj"), fontSize=11.sp)
            }
        }
        Text(tr("默认模型目录：$modelsDirPath", "Default models directory: $modelsDirPath"),fontSize=11.sp,lineHeight=17.sp,color=Muted)
        if(localNotice.isNotEmpty()) Text(localNotice,fontSize=12.sp,color=Green)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick={
                val scanned = onScanLocal()
                localDraft = scanned
                localNotice = if (scanned.modelPath.isNotBlank()) tr("已检测到模型：${File(scanned.modelPath).name}", "Found: ${File(scanned.modelPath).name}")
                    else tr("目录中未找到 .gguf 文件，请导入或推送模型", "No .gguf files found; import or push a model")
            }, enabled=enabled && !importing, modifier=Modifier.weight(1f).height(44.dp)) { Text(tr("扫描目录", "Scan folder"), fontSize=12.sp) }
            Button(onClick={ onSaveLocal(localDraft); localNotice = tr("已保存本地模型设置", "Local model settings saved") },
                enabled=enabled && !importing, modifier=Modifier.weight(1f).height(44.dp)) { Text(tr("保存本地配置", "Save local"), fontSize=12.sp) }
        }
        TextButton(onClick={ LocalModelRuntime.release(); localNotice = tr("已释放本地模型内存", "Local model memory released") }, enabled=enabled && !importing) {
            Text(tr("释放本地模型内存", "Release local model RAM"), fontSize=12.sp)
        }
        HorizontalDivider(color=Line)
        OptionRow("phone",tr("手机操作服务"),if(connected) tr("已连接 · 普通步骤自动执行") else tr("尚未连接，前往开启"),onClick=onConnect)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("限制应用范围"),fontSize=14.sp)
                Text(if (restrictApps) tr("仅使用你选中的应用") else tr("由助手从已安装应用中选择"),fontSize=12.sp,color=Muted)
            }
            Switch(restrictApps,onCheckedChange=onRestrict,enabled=enabled)
        }
        if (restrictApps) OptionRow("settings",tr("可用应用"),tr("已选择 $appCount 个外部应用", "$appCount apps selected"),onClick=onApps)
        OptionRow("spark",tr("手机工具"),tr("查看助手可以调用的能力。"),onClick=onTools)
        Text(tr("本版只读取界面文字，不采集截图。不支持验证码、支付、视觉页面和后台无人值守。"),fontSize=12.sp,lineHeight=19.sp,color=Muted)
        HorizontalDivider(color=Line)
        OptionRow("spark",tr("长期记忆"),tr("查看、修改和删除助手记住的偏好与常用信息。"),onClick=onMemory)
        OptionRow("spark",tr("学习与经验"),tr("查看习惯候选、应用操作经验，纠正或停用旧方法。"),onClick=onLearning)
        OptionRow("chat",tr("对话与任务历史"),tr("自动保存在本机，可从侧边栏搜索、重命名和删除。"),onClick=onHistory)
        Text(tr("卸载应用或清除应用数据会删除历史记录。"),fontSize=11.sp,color=Muted)
        Text("LifeBuddy · 0.2.0-alpha18",fontSize=11.sp,color=Muted)
    }
}

@Composable
private fun AppPicker(apps: List<Pair<String,String>>,selected: Set<String>,enabled: Boolean,onChange: (Set<String>) -> Unit,onDone: () -> Unit) {
    var search by remember {mutableStateOf("")}
    Column(Modifier.fillMaxHeight(.85f).padding(horizontal=24.dp).padding(bottom=20.dp)) {
        SheetHeading(tr("允许操作的应用"),tr("只读取与操作你选中的应用。内置练习页始终可用。"))
        OutlinedTextField(search,{search=it},placeholder={Text(tr("搜索应用"))},modifier=Modifier.fillMaxWidth(),singleLine=true,shape=RoundedCornerShape(16.dp))
        LazyColumn(Modifier.weight(1f).padding(top=12.dp)) {
            items(apps.filter {search.isBlank() || it.second.contains(search,true) || it.first.contains(search,true)},key={it.first}) { (pkg,label) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled=enabled) {onChange(if(pkg in selected) selected-pkg else selected+pkg)}.padding(vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {Text(label,fontSize=14.sp);Text(pkg,fontSize=10.sp,color=Muted,maxLines=1,overflow=TextOverflow.Ellipsis)}
                    Checkbox(pkg in selected,onCheckedChange={onChange(if(it) selected+pkg else selected-pkg)},enabled=enabled)
                }
            }
        }
        Button(onClick=onDone,modifier=Modifier.fillMaxWidth().height(48.dp)) {Text(tr("完成 · 已选择 ${selected.size} 个", "Done · ${selected.size} selected"))}
    }
}

private suspend fun importGgufToModelsDir(
    context: Context,
    uri: Uri,
    modelsDir: File,
    fallbackName: String,
): File? = withContext(Dispatchers.IO) {
    runCatching {
        modelsDir.mkdirs()
        var displayName = fallbackName
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val candidate = cursor.getString(idx)?.trim().orEmpty()
                    if (candidate.isNotBlank()) displayName = candidate
                }
            }
        }
        val safeName = displayName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .let { if (it.endsWith(".gguf", ignoreCase = true)) it else "$it.gguf" }
        val target = File(modelsDir, safeName)
        val tmp = File(modelsDir, "$safeName.part")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, bufferSize = 256 * 1024) }
        } ?: return@runCatching null
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "rename failed" }
        target
    }.getOrNull()
}
