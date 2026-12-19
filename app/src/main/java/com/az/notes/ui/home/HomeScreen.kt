package com.az.notes.ui.home

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.VerticalAlignTop
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.az.notes.R
import com.az.notes.data.media.AttachmentRepository
import com.az.notes.domain.model.ConflictMergeState
import com.az.notes.domain.model.FileNode
import com.az.notes.ui.common.resolve
import com.az.notes.ui.common.showTimedSnackbar
import com.az.notes.ui.components.MoveTargetDialog
import com.az.notes.ui.components.RenameDialog
import com.az.notes.ui.components.SyncConfirmDialog
import com.az.notes.ui.components.SyncProgressDialog
import com.az.notes.ui.components.SyncResultDialog
import com.az.notes.ui.notes.NoteListItem
import com.az.notes.ui.notes.NotesViewModel
import com.az.notes.ui.sync.SyncPhase
import com.az.notes.ui.sync.SyncViewModel
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * 主界面（§5.1 重设计）：抽屉菜单 + 笔记卡片列表。
 * 左上角抽屉 → 设置入口；右上角 → 立即同步 / 搜索 / 排序；右下角新建浮层 → 三个快捷动作 + 加号
 * （列表向下滚动时隐藏、往回划时出现）；下拉刷新；条目右侧 ⋮ → 收藏 / 重命名 / 移动 / 删除
 * （文件夹除收藏外同样支持）；文件夹可点击进入；隐藏 '.' 开头项。
 *
 * 立即同步不离开本页：扫描进度、变更清单确认与结果均以弹窗展示
 * （与同步页共用 [SyncConfirmDialog] 等组件）；同步配置仍从设置 → 同步进入。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    onOpenFile: (String) -> Unit,
    /** 新建待办后直接进入待办预览页（fresh=true：退出时无条目则清理占位文件） */
    onOpenTask: (String) -> Unit,
    onOpenEditor: (path: String, fresh: Boolean, fromShare: Boolean) -> Unit,
    onOpenTrash: () -> Unit,
    onOpenFavorites: () -> Unit,
    /** 标签页（抽屉入口，位于收藏夹下方）：全库 #标签 聚合 */
    onOpenTags: () -> Unit,
    /** 最近查看页（抽屉入口，位于标签下方）：最近打开过的笔记 */
    onOpenRecent: () -> Unit,
    onOpenGallery: () -> Unit,
    /** AI 对话页（B2）：抽屉入口 */
    onOpenAiChat: () -> Unit,
    onSettings: () -> Unit,
    /** 顶栏切换当前仓库（记忆为下次启动 / 分享的目标仓库） */
    onSwitchVault: (String) -> Unit,
    /** 顶栏仓库菜单 → 仓库管理页 */
    onOpenVaults: () -> Unit,
    /** 系统分享 / 内容传送门传入的待写入文本（null = 无） */
    sharedText: String? = null,
    onSharedTextConsumed: () -> Unit = {},
    /** 系统分享（image 类型）传入的待导入图片 URI（null = 无）；与文本互斥 */
    sharedImageUri: Uri? = null,
    onSharedImageConsumed: () -> Unit = {},
    viewModel: NotesViewModel = hiltViewModel(),
    syncViewModel: SyncViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val syncState by syncViewModel.state.collectAsStateWithLifecycle()
    val conflicts by syncViewModel.conflicts.collectAsStateWithLifecycle()
    val syncRunning by viewModel.syncRunning.collectAsStateWithLifecycle()
    val syncCompletedAt by viewModel.syncCompletedAt.collectAsStateWithLifecycle()
    val searchHistory by viewModel.searchHistory.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    // 发送到通知栏（Android 13+ 先申请通知权限）：待发送笔记暂存到权限回调里
    var pendingNotificationNode by remember { mutableStateOf<FileNode?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val node = pendingNotificationNode
        pendingNotificationNode = null
        if (granted && node != null) {
            viewModel.sendToNotification(node)
        } else if (!granted) {
            Toast.makeText(
                context,
                context.getString(R.string.msg_notification_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    var searchActive by rememberSaveable { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<NoteListItem?>(null) }
    var deleteTarget by remember { mutableStateOf<NoteListItem?>(null) }
    // 删除确认时的附件引用统计（仅笔记、开关开启时非 null）
    var deleteReferenced by remember { mutableStateOf<AttachmentRepository.ReferencedAttachments?>(null) }
    // 删除确认时的反链影响（索引未就绪时只报“未检查”，不会为它触发全库扫描）
    var deleteImpact by remember { mutableStateOf<com.az.notes.ui.notes.DeleteImpact?>(null) }
    var newFolderDialog by remember { mutableStateOf(false) }
    var moveDialog by remember { mutableStateOf(false) }
    var moveSingle by remember { mutableStateOf<String?>(null) }
    var lastBackAt by remember { mutableStateOf(0L) }
    var dragActive by remember { mutableStateOf(false) }

    // 列表滚动状态提升到本层：新建浮层的滚动隐藏 / 出现需在同一列表状态上监听
    val listState = rememberLazyListState()
    var fabVisible by remember { mutableStateOf(true) }
    val fabTriggerPx = with(LocalDensity.current) { 24.dp.roundToPx() }
    // 新建浮层显隐跟随列表滚动：向下滚动（看后面的内容）累计超过阈值 → 隐藏；
    // 向上滚动（往回划、看前面的内容）累计超过阈值 → 出现；回到列表顶部恒显示
    LaunchedEffect(listState) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        var accumulated = 0
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                val step = if (index == prevIndex) abs(offset - prevOffset) else fabTriggerPx
                val forward = index > prevIndex || (index == prevIndex && offset > prevOffset)
                val backward = index < prevIndex || (index == prevIndex && offset < prevOffset)
                accumulated = when {
                    forward -> accumulated + step
                    backward -> accumulated - step
                    else -> accumulated
                }
                when {
                    accumulated >= fabTriggerPx -> {
                        accumulated = 0
                        fabVisible = false
                    }
                    accumulated <= -fabTriggerPx -> {
                        accumulated = 0
                        fabVisible = true
                    }
                }
                if (index == 0 && offset == 0) {
                    accumulated = 0
                    fabVisible = true
                }
                prevIndex = index
                prevOffset = offset
            }
    }

    // 回到顶部：与新建浮层同步显隐——向上回划（浮层出现）且列表离开顶部一定距离后于页面顶部居中浮现；
    // 回到列表顶部即消失
    val backTopThresholdPx = with(LocalDensity.current) { 48.dp.roundToPx() }
    val showBackTop by remember(listState) {
        derivedStateOf {
            fabVisible &&
                (listState.firstVisibleItemIndex > 0 ||
                    listState.firstVisibleItemScrollOffset > backTopThresholdPx)
        }
    }

    // 首次进入 / 从阅读、编辑页返回时静默重读当前目录，保证修改时间与预览最新
    LaunchedEffect(Unit) { viewModel.onScreenEntered() }

    // 选定删除目标时异步统计其引用附件（开关关闭 / 目录时为 null，对话框走原路径）
    LaunchedEffect(deleteTarget) {
        val target = deleteTarget
        deleteReferenced = if (target != null) viewModel.referencedAttachmentsFor(target.node) else null
        deleteImpact = target?.let { viewModel.deleteBacklinkImpact(listOf(it.node.absolutePath)) }
    }

    // 一次性提示（重命名/删除/收藏等结果）；携带撤销动作时显示横幅与「撤销」按钮，
    // 统一限时 5 秒后自动消失（超时视为放弃撤销）
    val undoLabel = stringResource(R.string.action_undo)
    LaunchedEffect(state.message) {
        val msg = state.message ?: return@LaunchedEffect
        try {
            val result = snackbarHostState.showTimedSnackbar(
                message = msg.text.resolve(context),
                actionLabel = if (msg.undo != null) undoLabel else null
            )
            if (result == SnackbarResult.ActionPerformed) msg.undo?.invoke()
        } finally {
            // 正常结束或离开页面（协程取消）都消费本条：返回不再重放
            viewModel.consumeMessage(msg)
        }
    }

    // 立即同步的一次性提示（尚未配置 / 正在同步中 / 未选 Vault 等）
    LaunchedEffect(syncState.testMessage) {
        val message = syncState.testMessage?.resolve(context) ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        syncViewModel.clearTestMessage()
    }

    // 同步（手动或自动）完成后静默重读当前目录（可能从云端拉下了新文件）
    LaunchedEffect(syncCompletedAt) {
        if (syncCompletedAt > 0L) viewModel.onScreenEntered()
    }

    // 系统分享 / 文本处理（ACTION_SEND / ACTION_PROCESS_TEXT）传入的内容：新建笔记并进入编辑页
    // （fromShare = true：编辑页返回即退出应用，顶栏提供“回列表”入口）
    LaunchedEffect(sharedText) {
        val text = sharedText ?: return@LaunchedEffect
        onSharedTextConsumed()
        viewModel.createNoteFromShare(text) { path -> onOpenEditor(path, false, true) }
    }

    // 系统分享图片（ACTION_SEND image/*）：导入图片新建图文笔记并进入编辑页（fromShare=true）
    LaunchedEffect(sharedImageUri) {
        val uri = sharedImageUri ?: return@LaunchedEffect
        onSharedImageConsumed()
        viewModel.createNoteFromSharedImage(uri) { path -> onOpenEditor(path, false, true) }
    }

    // 接收跨应用拖入的纯文本（ColorOS 内容传送门等）；拖拽悬停期间显示“松开新建”提示
    val onDropText by rememberUpdatedState<(String) -> Unit> { text ->
        viewModel.createNoteFromShare(text) { path -> onOpenEditor(path, false, false) }
    }
    val dragTarget = remember {
        object : DragAndDropTarget {
            override fun onStarted(event: DragAndDropEvent) {
                dragActive = true
            }

            override fun onEntered(event: DragAndDropEvent) {
                dragActive = true
            }

            override fun onExited(event: DragAndDropEvent) {
                dragActive = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                dragActive = false
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                dragActive = false
                val clip = event.toAndroidDragEvent().clipData ?: return false
                val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return false
                if (text.isBlank()) return false
                onDropText(text)
                return true
            }
        }
    }

    // 系统返回：优先退出搜索 / 多选，其次返回上一级目录，根目录下双击返回才退出应用
    BackHandler(enabled = searchActive) {
        // 退出搜索前记录历史（非空才入历史，去重后置顶）
        viewModel.recordSearchQuery(state.searchQuery)
        searchActive = false
        viewModel.clearSearch()
    }
    BackHandler(enabled = !searchActive && !state.selectMode && !state.atRoot) { viewModel.navigateUp() }
    BackHandler(enabled = !searchActive && !state.selectMode && state.atRoot) {
        val now = System.currentTimeMillis()
        if (now - lastBackAt <= DOUBLE_BACK_EXIT_MS) {
            (context as? Activity)?.finish()
        } else {
            lastBackAt = now
            Toast.makeText(
                context,
                context.getString(R.string.home_double_back_exit),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    // 多选模式最后注册：系统返回优先退出选择（与搜索互斥）
    BackHandler(enabled = state.selectMode) { viewModel.exitSelectMode() }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            // 抽屉按“大半屏”宽度拉出（约 72%），不覆盖全屏
            ModalDrawerSheet(modifier = Modifier.fillMaxWidth(0.72f)) {
                DrawerContent(
                    vaultName = state.currentVaultName,
                    vaultPath = state.vaultPath,
                    trashEnabled = state.trashEnabled,
                    onFavorites = {
                        scope.launch { drawerState.close() }
                        onOpenFavorites()
                    },
                    onTags = {
                        scope.launch { drawerState.close() }
                        onOpenTags()
                    },
                    onRecent = {
                        scope.launch { drawerState.close() }
                        onOpenRecent()
                    },
                    onOpenAiChat = {
                        scope.launch { drawerState.close() }
                        onOpenAiChat()
                    },
                    onGallery = {
                        scope.launch { drawerState.close() }
                        onOpenGallery()
                    },
                    onTrash = {
                        scope.launch { drawerState.close() }
                        onOpenTrash()
                    },
                    onSettings = {
                        scope.launch { drawerState.close() }
                        onSettings()
                    }
                )
            }
        }
    ) {
        Scaffold(
            topBar = {
                HomeTopBar(
                    title = state.currentDirName
                        ?: state.currentVaultName
                        ?: stringResource(R.string.app_name),
                    vaultName = state.currentVaultName ?: stringResource(R.string.app_name),
                    // 隐藏的仓库不出现在切换列表（仓库管理页仍可见并可就地恢复显示）
                    vaults = state.vaults.filterNot { it.hidden },
                    currentVaultId = state.currentVaultId,
                    atRoot = state.atRoot,
                    searchActive = searchActive,
                    searchQuery = state.searchQuery,
                    sortOrder = state.sortOrder,
                    selectMode = state.selectMode,
                    selectedCount = state.selectedPaths.size,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onNavigateUp = { viewModel.navigateUp() },
                    onSearchOpen = { searchActive = true },
                    onSearchClose = {
                        // 退出搜索前记录历史（非空才入历史，去重后置顶）
                        viewModel.recordSearchQuery(state.searchQuery)
                        searchActive = false
                        viewModel.clearSearch()
                    },
                    onSearchQueryChange = viewModel::onSearchQueryChange,
                    onSortSelected = viewModel::setSortOrder,
                    // 同步入口仅配置了同步账号后出现（loaded 前不显示，避免「出现又消失」闪烁）
                    syncConfigured = syncState.loaded && syncState.config.configured,
                    onSync = { syncViewModel.startSync() },
                    conflictCount = conflicts.count {
                        it.mergeState == ConflictMergeState.MERGED_MARKED.name ||
                            it.mergeState == ConflictMergeState.FAILED.name
                    },
                    syncActive = syncRunning,
                    onExitSelect = { viewModel.exitSelectMode() },
                    onSelectAll = { viewModel.toggleSelectAll() },
                    onFavoriteSelected = { viewModel.favoriteSelected() },
                    onMoveSelected = {
                        viewModel.loadMoveTargets()
                        moveDialog = true
                    },
                    onMergeSelected = { viewModel.requestMergeSelected() },
                    onDeleteSelected = { viewModel.deleteSelected() },
                    onSwitchVault = onSwitchVault,
                    onManageVaults = onOpenVaults
                )
            },
            floatingActionButton = {
                // 新建浮层：三个快捷动作横条（主题色背景）；列表向下滚动时隐藏、往回划时出现；
                // 搜索态 / 多选态整体隐藏（搜索中不需要新建入口；多选时应专注批量操作）
                AnimatedVisibility(
                    visible = fabVisible && !searchActive && !state.selectMode,
                    enter = fadeIn() + slideInVertically(),
                    exit = fadeOut() + slideOutVertically()
                ) {
                    NewFabBar(
                        onCreateNote = {
                            viewModel.createNote { path -> onOpenEditor(path, true, false) }
                        },
                        onCreateTask = {
                            // 新建待办直接进入待办预览页（而非文本编辑页）
                            viewModel.createTaskNote { path -> onOpenTask(path) }
                        },
                        onCreateFolder = { newFolderDialog = true }
                    )
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) }
        ) { inner ->
            Box(modifier = Modifier.fillMaxSize().padding(inner)) {
                NotesListContent(
                    state = state,
                    searchActive = searchActive,
                    listState = listState,
                    searchHistory = searchHistory,
                    modifier = Modifier
                        .fillMaxSize()
                        .dragAndDropTarget(
                            shouldStartDragAndDrop = { event ->
                                event.mimeTypes().any { it.startsWith("text/") }
                            },
                            target = dragTarget
                        ),
                    onOpen = { item ->
                        // 打开搜索结果即视为一次有效搜索：记录历史并置顶
                        viewModel.recordSearchQuery(state.searchQuery)
                        if (item.node.isDirectory) {
                            viewModel.enterDir(item.node)
                        } else {
                            onOpenFile(item.node.absolutePath)
                        }
                    },
                    onRename = { renameTarget = it },
                    onDelete = { deleteTarget = it },
                    onRefresh = viewModel::refresh,
                    onLongPress = { item -> viewModel.enterSelectMode(item.node.absolutePath) },
                    onToggleSelect = { item -> viewModel.toggleSelected(item.node.absolutePath) },
                    onToggleFavorite = { item -> viewModel.toggleFavorite(item.node) },
                    onTogglePin = { item -> viewModel.togglePin(item.node) },
                    onMove = { item ->
                        viewModel.loadMoveTargets()
                        moveSingle = item.node.absolutePath
                    },
                    onDuplicate = { item -> viewModel.copyNote(item.node) },
                    onSendToNotification = { item ->
                        val node = item.node
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pendingNotificationNode = node
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            viewModel.sendToNotification(node)
                        }
                    },
                    onSearchHistorySelect = { query -> viewModel.onSearchQueryChange(query) },
                    onSearchHistoryRemove = { query -> viewModel.removeSearchHistory(query) },
                    onSearchHistoryClear = { viewModel.clearSearchHistory() },
                    onLoadMore = { viewModel.loadMore() }
                )
                // 回到顶部：与新建浮层同步（向上回划出现）、离开顶部后浮现于页面顶部居中；
                // 尺寸与下拉刷新指示器一致（容器 40dp、内部旋转图标 20dp）。
                // 入场/退场只做淡入淡出 + 轻微竖向位移，不做缩放：缩放期间阴影层在部分机型上
                // 会先以矩形轮廓渲染（视觉上“先方后圆”），去掉缩放后按钮全程保持圆形。
                AnimatedVisibility(
                    visible = showBackTop,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 8.dp),
                    enter = fadeIn(tween(120)) + slideInVertically(tween(120)) { -it / 3 },
                    exit = fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it / 3 }
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .shadow(3.dp, CircleShape)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { scope.launch { listState.animateScrollToItem(0) } },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VerticalAlignTop,
                            contentDescription = stringResource(R.string.home_back_to_top),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                // 拖拽悬停提示：松开即把内容保存为新笔记
                if (dragActive) {
                    Surface(
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        shadowElevation = 6.dp
                    ) {
                        Text(
                            text = stringResource(R.string.home_drop_hint),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                        )
                    }
                }
            }
        }
    }

    // 条目右侧 ⋮ 弹窗：重命名 / 删除
    renameTarget?.let { target ->
        RenameDialog(
            initialName = editableName(target.node),
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                viewModel.rename(target.node, newName)
                renameTarget = null
            }
        )
    }

    // ASK 模式：改名 / 移动前先告知影响面，由用户决定是否改写链接
    state.linkConfirmAffected?.let { affected ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { viewModel.answerLinkConfirm(update = false) },
            title = { androidx.compose.material3.Text(stringResource(R.string.link_confirm_title)) },
            text = {
                androidx.compose.material3.Text(
                    stringResource(R.string.link_confirm_message, affected)
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = { viewModel.answerLinkConfirm(update = true) }
                ) { androidx.compose.material3.Text(stringResource(R.string.link_confirm_update)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { viewModel.answerLinkConfirm(update = false) }
                ) { androidx.compose.material3.Text(stringResource(R.string.link_confirm_skip)) }
            }
        )
    }

    // 合并笔记：可调整追加顺序（最多 10 篇），确认后合并并移除源笔记
    state.mergeCandidates?.let { candidates ->
        MergeNotesDialog(
            paths = candidates,
            onDismiss = viewModel::dismissMergeDialog,
            onConfirm = { ordered -> viewModel.mergeNotes(ordered) }
        )
    }

    deleteTarget?.let { target ->
        DeleteDialog(
            node = target.node,
            referenced = deleteReferenced,
            backlinkImpact = deleteImpact,
            onDismiss = { deleteTarget = null },
            onConfirm = { alsoTrashAttachments ->
                // 复用打开对话框时已查的引用索引，避免确认后再全库重扫
                viewModel.delete(target.node, alsoTrashAttachments, deleteReferenced?.exclusiveFiles)
                deleteTarget = null
            }
        )
    }

    if (newFolderDialog) {
        NewFolderDialog(
            onDismiss = { newFolderDialog = false },
            onConfirm = { name ->
                viewModel.createFolder(name)
                newFolderDialog = false
            }
        )
    }

    // 移动：目标文件夹选择（批量 / 单条共用；加载中先展示进度；与编辑页共用组件）
    // 顶部队列可切换目标仓库（不显示隐藏仓库）；根目录行以目标仓库为准
    if (moveDialog || moveSingle != null) {
        MoveTargetDialog(
            vaultPath = state.moveTargetVaultPath,
            targets = state.moveTargets,
            onDismiss = {
                moveDialog = false
                moveSingle = null
            },
            onSelect = { dir ->
                val single = moveSingle
                if (single != null) viewModel.moveTo(single, dir) else viewModel.moveSelectedTo(dir)
                moveDialog = false
                moveSingle = null
            },
            vaults = state.vaults.filterNot { it.hidden },
            selectedVaultId = state.moveTargetVaultId,
            onSelectVault = { viewModel.loadMoveTargetsFor(it) },
            onCreateFolder = viewModel::createMoveTargetFolder
        )
    }

    // —— 立即同步：进度 → 变更清单确认 → 结果，三段弹窗均不离开本页 ——
    when (syncState.phase) {
        SyncPhase.SCANNING -> SyncProgressDialog(
            statusText = syncState.statusText.resolve(),
            done = 0,
            total = 0,
            executing = false
        )
        SyncPhase.EXECUTING -> SyncProgressDialog(
            statusText = syncState.statusText.resolve(),
            done = syncState.progressDone,
            total = syncState.progressTotal,
            executing = true
        )
        SyncPhase.AWAIT_CONFIRM -> syncState.plan?.let { plan ->
            SyncConfirmDialog(
                plan = plan,
                onConfirm = syncViewModel::confirmExecute,
                onDismiss = syncViewModel::cancelPlan
            )
        }
        SyncPhase.DONE -> SyncResultDialog(
            summary = syncState.summary,
            error = null,
            onDismiss = syncViewModel::dismissResult
        )
        SyncPhase.ERROR -> SyncResultDialog(
            summary = null,
            error = syncState.error,
            onDismiss = syncViewModel::dismissResult
        )
        SyncPhase.TESTING, SyncPhase.IDLE -> Unit
    }
}

/** 双击返回退出的时间窗口（毫秒）。 */
private const val DOUBLE_BACK_EXIT_MS = 2000L

/**
 * 新建浮层：三个独立圆形按钮「新建笔记 / 新建待办 / 新建文件夹」
 * （主题色底 + 阴影，点击区 56dp、图标 26dp，略大于普通图标按钮）。
 */
@Composable
private fun NewFabBar(
    onCreateNote: () -> Unit,
    onCreateTask: () -> Unit,
    onCreateFolder: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        FabCircle(Icons.Outlined.Edit, stringResource(R.string.home_new_note), onCreateNote)
        FabCircle(Icons.Filled.Checklist, stringResource(R.string.home_new_task), onCreateTask)
        FabCircle(
            Icons.Outlined.CreateNewFolder,
            stringResource(R.string.home_new_folder),
            onCreateFolder
        )
    }
}

/** 浮层内单个圆形动作按钮（主题色底 + 阴影；图标随 onPrimary 着色）。 */
@Composable
private fun FabCircle(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(56.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(26.dp)
        )
    }
}
