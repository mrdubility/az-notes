package com.az.notes.ui.notes

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.az.notes.R
import com.az.notes.data.media.AttachmentRepository
import com.az.notes.data.media.ImageImportRepository
import com.az.notes.data.notification.NoteNotifier
import com.az.notes.data.settings.SettingsRepository
import com.az.notes.data.storage.LinkRewriter
import com.az.notes.data.storage.TrashItem
import com.az.notes.data.storage.TrashRepository
import com.az.notes.data.storage.VaultLinkIndex
import com.az.notes.data.storage.VaultNameIndex
import com.az.notes.data.storage.VaultRepository
import com.az.notes.data.sync.SyncEngine
import com.az.notes.data.sync.SyncRunNotifier
import com.az.notes.domain.markdown.FrontmatterParser
import com.az.notes.domain.model.AppSettings
import com.az.notes.domain.model.FileNode
import com.az.notes.domain.model.NoteSortOrder
import com.az.notes.domain.model.LinkUpdateMode
import com.az.notes.domain.model.VaultInfo
import com.az.notes.domain.notes.resolveStartFolder
import com.az.notes.domain.notes.splitPinnedNotes
import com.az.notes.ui.common.UiMessage
import com.az.notes.ui.common.UiText
import com.az.notes.ui.common.CreateFolderResult
import com.az.notes.ui.common.createVaultSubfolder
import com.az.notes.ui.common.toUiText
import com.az.notes.work.SyncScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.LinkedHashMap
import javax.inject.Inject

/**
 * 主页列表条目：文件夹仅展示名称；笔记附带正文预览与（搜索时的）所在目录。
 */
data class NoteListItem(
    val node: FileNode,
    val preview: String = "",
    val subtitle: String? = null,
    /** 搜索命中区间（[highlightInTitle] 为 true 时相对文件名，否则相对 [preview]） */
    val highlight: List<IntRange> = emptyList(),
    /** 命中在标题上而不是正文预览上 */
    val highlightInTitle: Boolean = false
)

/**
 * 删除前的反链影响：[indexReady] 为 false 表示链接索引未就绪（未做检查，不因此触发全库扫描），
 * [backlinks] 为被引用的处数。
 */
data class DeleteImpact(val backlinks: Int = 0, val indexReady: Boolean = false)

data class NotesUiState(
    val vaultPath: String? = null,
    /** 仓库注册表与当前仓库 id（顶栏仓库切换器的数据源） */
    val vaults: List<VaultInfo> = emptyList(),
    val currentVaultId: String? = null,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    /** 已进入的目录栈（绝对路径，根目录为空）；last 即当前目录 */
    val dirStack: List<String> = emptyList(),
    val items: List<NoteListItem> = emptyList(),
    val searchQuery: String = "",
    val searching: Boolean = false,
    val searchResults: List<NoteListItem> = emptyList(),
    val sortOrder: NoteSortOrder = NoteSortOrder.MODIFIED_DESC,
    /** 是否启用回收站（关闭时删除直接物理删除、抽屉隐藏入口） */
    val trashEnabled: Boolean = true,
    /** 收藏的笔记相对路径集合（仅本地，不参与同步） */
    val favoritePaths: Set<String> = emptySet(),
    /** 置顶的笔记相对路径集合（仅本地；仅在所在文件夹列表生效） */
    val pinnedPaths: Set<String> = emptySet(),
    /** 是否还有后续批次未装载（滚动到底自动加载） */
    val hasMore: Boolean = false,
    /** 多选模式（长按进入）：批量移动笔记 */
    val selectMode: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    /** 待合并笔记路径（非 null = 显示合并排序对话框；已按当前列表顺序排列） */
    val mergeCandidates: List<String>? = null,
    /** 批量移动对话框的目标文件夹列表（null = 尚未加载） */
    val moveTargets: List<FileNode>? = null,
    /** 移动对话框的目标仓库 id（null = 未指定；打开时默认当前仓库） */
    val moveTargetVaultId: String? = null,
    val error: UiText? = null,
    /** 一次性提示（Snackbar），消费后清空；携带撤销动作时横幅右侧显示「撤销」按钮 */
    val message: UiMessage? = null,
    /** ASK 模式下待确认的链接改写影响面（null = 无待确认） */
    val linkConfirmAffected: Int? = null
) {
    val currentDir: String? get() = dirStack.lastOrNull()
    val atRoot: Boolean get() = dirStack.isEmpty()
    val currentDirName: String?
        get() = dirStack.lastOrNull()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    /** 当前仓库的展示名（顶栏标题 / 抽屉 / 收藏夹与回收站标注） */
    val currentVaultName: String?
        get() = vaults.firstOrNull { it.id == currentVaultId }?.name
    /** 移动对话框目标仓库的根路径（「根目录」行与目录树均以它为准） */
    val moveTargetVaultPath: String?
        get() = vaults.firstOrNull { it.id == moveTargetVaultId }?.path
}

/**
 * 主页笔记列表 ViewModel：单层列目录（隐藏 '.' 开头项）、
 * 排序（修改时间/名称）、递归搜索、重命名、移动、删除、新建笔记/文件夹。
 * 所有文件操作在 `Dispatchers.IO` 执行；偏好变化（Vault / 排序 / 预览字符数）自动重载。
 * 重命名 / 移动成功后额外把改名同步到云端（MOVE），避免下次同步退化为删除 + 重传；
 * 新建 / 改名 / 移动 / 删除后还会调度一次防抖自动同步。
 * 同步运行状态来自 [SyncRunNotifier]：顶栏“同步中”指示与同步完成后刷新。
 */
@HiltViewModel
class NotesViewModel @Inject constructor(
    private val vaultRepository: VaultRepository,
    private val vaultNameIndex: VaultNameIndex,
    private val linkRewriter: LinkRewriter,
    private val linkIndex: VaultLinkIndex,
    private val settingsRepository: SettingsRepository,
    private val trashRepository: TrashRepository,
    private val attachmentRepository: AttachmentRepository,
    private val imageImportRepository: ImageImportRepository,
    private val noteNotifier: NoteNotifier,
    private val syncEngine: SyncEngine,
    private val syncScheduler: SyncScheduler,
    syncRunNotifier: SyncRunNotifier
) : ViewModel() {

    private val _state = MutableStateFlow(NotesUiState())
    val state: StateFlow<NotesUiState> = _state.asStateFlow()

    /** 是否有同步（手动/自动）正在执行：主页顶栏“同步中”指示。 */
    val syncRunning: StateFlow<Boolean> = syncRunNotifier.running

    /** 最近一次同步完成时间戳（0 = 进程内尚未完成过）：据此在同步完成后静默刷新列表。 */
    val syncCompletedAt: StateFlow<Long> = syncRunNotifier.lastCompletedAt

    private var currentSettings = AppSettings()
    private var initialized = false
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var searchJob: Job? = null

    /** 列表装载世代号：reload 后旧批次（loadMore）的写回作废 */
    private var listingGeneration = 0

    /** 当前目录尚未装载预览的后续笔记（滚动到底逐批加载） */
    private var pendingNotes: List<FileNode> = emptyList()

    /** 冷启动「启动时进入文件夹」是否已处理（进程内只跳一次，返回主页 / 切仓库不再跳） */
    private var startFolderApplied = false

    /** ASK 模式下的待确认请求（await 期间挂起改名 / 移动流程）。 */
    private var linkConfirmDeferred: CompletableDeferred<Boolean>? = null

    /** 链接索引预热是否已发起（仅一次，避免每次进主页都全局扫一遍）。 */
    private var linkIndexPrewarmed = false

    /** 启动目录解析中：阻断 onScreenEntered 抢先装载根目录（避免闪动与位置漂移） */
    private var pendingStartEntry = false

    /**
     * 笔记显示顺序快照（绝对路径，与 [orderSnapshotDir] 配对）：编辑返回、增删改等
     * 重载时按它保持条目位置（标题 / 时间 / 预览仍取最新）；下拉刷新、切换目录、
     * 改排序时按最新排序重排并重建快照。新建 / 移入的新笔记按最新排序置于顶部。
     */
    private var orderSnapshot: List<String>? = null
    private var orderSnapshotDir: String? = null

    /**
     * 正文预览内存缓存（绝对路径 → 文件 mtime + 预览）：跨目录往返与重复刷新零重读。
     * 按访问序 LRU：超限时逐出最久未访问条目而非清空整表（避免周期性命中率归零）；
     * [Collections.synchronizedMap] 保证多协程（列表装载 / 搜索）并发访问安全。
     */
    private val previewCache: MutableMap<String, CachedPreview> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, CachedPreview>(256, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, CachedPreview>
                ): Boolean = size > PREVIEW_CACHE_LIMIT
            }
        )

    init {
        viewModelScope.launch {
            settingsRepository.settings.collect { applySettings(it) }
        }
    }

    private fun applySettings(s: AppSettings) {
        val prev = currentSettings
        currentSettings = s
        _state.update {
            it.copy(
                sortOrder = s.sortOrder,
                trashEnabled = s.trashEnabled,
                favoritePaths = s.favoritePaths,
                pinnedPaths = s.pinnedPaths,
                vaults = s.vaults,
                currentVaultId = s.currentVaultId
            )
        }

        when {
            s.vaultPath != prev.vaultPath -> {
                _state.update {
                    it.copy(
                        vaultPath = s.vaultPath,
                        dirStack = emptyList(),
                        items = emptyList(),
                        searchQuery = "",
                        searchResults = emptyList(),
                        selectMode = false,
                        selectedPaths = emptySet(),
                        mergeCandidates = null,
                        moveTargets = null,
                        moveTargetVaultId = null
                    )
                }
                if (s.vaultPath.isNullOrBlank()) {
                    initialized = false
                    _state.update { it.copy(loading = false, error = UiText.of(R.string.home_no_vault)) }
                } else {
                    initialized = true
                    // 冷启动（首次偏好回流）且配置了启动目录：先解析目录再装载，只发一次装载
                    // （避免先载根目录再跳目录造成闪动与滚动位置漂移）
                    val startRelative = if (startFolderApplied) null else s.startFolder
                    startFolderApplied = true
                    if (startRelative != null) {
                        pendingStartEntry = true
                        viewModelScope.launch {
                            val vault = s.vaultPath ?: return@launch
                            val startDir = runCatching {
                                withContext(Dispatchers.IO) {
                                    resolveStartFolder(vault, startRelative) { File(it).isDirectory }
                                }
                            }.getOrNull()
                            // 目录不存在 / 越界：回落根目录（保留偏好，便于临时不可用后恢复）
                            if (startDir != null) {
                                _state.update { it.copy(dirStack = listOf(startDir)) }
                            }
                            pendingStartEntry = false
                            reloadItems(pullRefresh = false, keepLoadedNotes = false)
                        }
                    } else {
                        // 已切换仓库 / 未配置启动目录：新仓库列表从头装载
                        reloadItems(pullRefresh = false, keepLoadedNotes = false)
                    }
                }
            }
            // 预览字符数 / 排序方式变化：保持当前目录重新加载
            initialized && !pendingStartEntry &&
                (s.previewChars != prev.previewChars || s.sortOrder != prev.sortOrder) -> {
                if (s.previewChars != prev.previewChars) previewCache.clear() // 预览长度变化：缓存失效
                // 改排序：按新排序立即重排；仅预览长度变化：保持现有条目位置
                reloadItems(pullRefresh = false, preserveOrder = s.sortOrder == prev.sortOrder)
            }
            // 置顶变化：保序重载（置顶项立即跳到最前，其余条目保持原位）
            initialized && !pendingStartEntry && s.pinnedPaths != prev.pinnedPaths ->
                reloadItems(pullRefresh = false, preserveOrder = true)
        }
    }

    /** 进入主页（含从阅读/编辑页返回）时调用：静默重读当前目录，条目保持原位（内容取最新）。 */
    fun onScreenEntered() {
        // 启动目录解析中：等解析完成后的首次装载，避免先载根目录再跳
        if (pendingStartEntry) return
        if (initialized) reloadItems(pullRefresh = false, preserveOrder = true)
        prewarmLinkIndex()
    }

    /**
     * 链接索引预热：主页就绪后后台建一次（TTL 内复用）。
     * 目的是把改名 / 移动所需的“改前解析快照”从**点下重命名那一刻的冷扫**移走，
     * 避免用户操作时卡一次全库扫描；失败静默（真到改写时仍会重试）。
     */
    private fun prewarmLinkIndex() {
        if (linkIndexPrewarmed) return
        val vault = currentSettings.vaultPath ?: return
        linkIndexPrewarmed = true
        viewModelScope.launch { runCatching { linkIndex.buildOrRefresh(vault) } }
    }

    /** 下拉刷新。 */
    fun refresh() {
        if (initialized) reloadItems(pullRefresh = true)
    }

    /** 进入子文件夹：保留当前列表直到新数据就绪，避免白屏 / 转圈闪动。 */
    fun enterDir(node: FileNode) {
        if (!node.isDirectory) return
        _state.update { it.copy(dirStack = it.dirStack + node.absolutePath) }
        // 目录已变化：不沿用旧目录的装载数量（避免新目录误装大量预览）
        reloadItems(pullRefresh = false, keepLoadedNotes = false)
    }

    /** 返回上一级；根目录时无操作。列表保留到新数据就绪，避免闪动。 */
    fun navigateUp() {
        val stack = _state.value.dirStack
        if (stack.isEmpty()) return
        _state.update { it.copy(dirStack = stack.dropLast(1)) }
        reloadItems(pullRefresh = false, keepLoadedNotes = false)
    }

    /** 切换排序方式（持久化，偏好变化后自动重排）。 */
    fun setSortOrder(order: NoteSortOrder) {
        viewModelScope.launch { settingsRepository.setSortOrder(order) }
    }

    /** 搜索输入（去抖 250ms，跨目录全局搜索：文件名 + 正文内容）。 */
    fun onSearchQueryChange(query: String) {
        _state.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _state.update { it.copy(searchResults = emptyList(), searching = false) }
            return
        }
        searchJob = viewModelScope.launch {
            delay(250)
            _state.update { it.copy(searching = true) }
            val vault = currentSettings.vaultPath
            val results = if (vault.isNullOrBlank()) {
                emptyList()
            } else {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val previewChars = currentSettings.previewChars
                        vaultRepository.searchNotes(vault, trimmed).map { hit ->
                            NoteListItem(
                                node = hit.node,
                                // 正文命中展示上下文片段，文件名命中展示正文预览
                                preview = hit.snippet ?: previewFor(hit.node, previewChars),
                                subtitle = hit.node.relativePath.substringBeforeLast('/', "").ifEmpty { null },
                                highlight = hit.ranges,
                                highlightInTitle = hit.snippet == null
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
            _state.update { it.copy(searchResults = results, searching = false) }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        _state.update { it.copy(searchQuery = "", searchResults = emptyList(), searching = false) }
    }

    // ---------------------------------------------------------------- 搜索历史

    /** 搜索历史（最近优先，上限 10 条；全局共享）。 */
    val searchHistory: StateFlow<List<String>> = settingsRepository.searchHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 记录一次搜索（非空、去重后置顶；打开结果与退出搜索时调用）。 */
    fun recordSearchQuery(query: String) {
        viewModelScope.launch { settingsRepository.addSearchHistory(query) }
    }

    /** 移除单条搜索历史。 */
    fun removeSearchHistory(query: String) {
        viewModelScope.launch { settingsRepository.removeSearchHistory(query) }
    }

    /** 清空全部搜索历史。 */
    fun clearSearchHistory() {
        viewModelScope.launch { settingsRepository.clearSearchHistory() }
    }

    /** 重命名（笔记保留/补全 .md 扩展名，文件夹仅清洗非法字符）；成功后把改名同步到云端。 */
    fun rename(node: FileNode, input: String) {
        viewModelScope.launch {
            val newName = resolveNewName(node, input)
            if (newName == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_invalid_name))) }
                return@launch
            }
            if (newName == node.name) return@launch
            val parent = File(node.absolutePath).parent
            if (parent == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_rename_failed))) }
                return@launch
            }
            val target = File(parent, newName).absolutePath
            // 链接改写计划必须在改名之前生成（要用改前解析结果判定哪些引用指向它）
            val plans = planLinkRewrites(mapOf(node.absolutePath to target))
            val ok = withContext(Dispatchers.IO) { vaultRepository.rename(node.absolutePath, target) }
            _state.update {
                it.copy(
                    message = UiMessage(
                        UiText.of(
                            if (ok) R.string.msg_renamed else R.string.msg_rename_failed_exists
                        )
                    )
                )
            }
            if (ok) {
                // 名字 / 别名索引立即失效：否则 TTL 窗口（10s / 60s）内新名字解析不到、旧名字仍可能命中
                vaultNameIndex.invalidate()
                migrateFavorite(node.absolutePath, target)
                migratePinned(node.absolutePath, target)
                // 顺序快照同步替换为新路径：重命名后条目保持原位
                orderSnapshot = orderSnapshot?.map { if (it == node.absolutePath) target else it }
                reloadItems(pullRefresh = false, preserveOrder = true)
                syncRemoteRename(node.absolutePath, target)
                scheduleSaveSync()
                showLinkRewrite(applyLinkRewrites(plans, setOf(node.absolutePath)))
            }
        }
    }

    /**
     * 生成改名 / 移动后的链接改写快照（设置关闭或无仓库时返回 null，不产生扫描）。
     * [moves] 必须是**文件级**的旧→新绝对路径映射（目录移动由 [expandMoves] 展开）。
     */
    private suspend fun planLinkRewrites(moves: Map<String, String>): LinkRewriter.Prepared? {
        val mode = currentSettings.linkUpdateMode
        if (mode == LinkUpdateMode.NEVER || moves.isEmpty()) return null
        val vault = currentSettings.vaultPath ?: return null
        // 索引未就绪时 plan 会冷扫一次全库：先给一次可见反馈
        if (!linkIndex.isReadyFor(vault)) {
            _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_links_checking))) }
        }
        val prepared = runCatching { linkRewriter.plan(vault, moves) }.getOrNull() ?: return null
        if (mode == LinkUpdateMode.ASK) {
            val affected = prepared.entries.values.sumOf { list ->
                list.count { (_, before) -> before != null && before in moves }
            }
            if (affected > 0 && !askLinkUpdate(affected)) return null
        }
        return prepared
    }

    /** ASK 模式：挂起等待用户在对话框里选择是否更新链接（取消 = 不改写，改名继续）。 */
    private suspend fun askLinkUpdate(affected: Int): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        linkConfirmDeferred = deferred
        _state.update { it.copy(linkConfirmAffected = affected) }
        return try {
            deferred.await()
        } finally {
            linkConfirmDeferred = null
            _state.update { s -> s.copy(linkConfirmAffected = null) }
        }
    }

    /** 链接改写确认框的回答（true = 更新链接）。 */
    fun answerLinkConfirm(update: Boolean) {
        linkConfirmDeferred?.complete(update)
    }

    /** 执行链接改写：登记同步强制上传（防指纹未变漏传）。 */
    private suspend fun applyLinkRewrites(
        prepared: LinkRewriter.Prepared?,
        succeeded: Set<String>
    ): LinkRewriter.Outcome? {
        if (prepared == null || succeeded.isEmpty()) return null
        val vault = currentSettings.vaultPath ?: return null
        val outcome = runCatching { linkRewriter.apply(prepared, succeeded) }.getOrNull() ?: return null
        if (outcome.links > 0) {
            currentSettings.currentVaultId?.let {
                syncEngine.markForcedUpload(it, outcome.relativePaths(vault))
            }
        }
        return outcome
    }

    /** 链接改写结果的一次性提示（未命中 / 被截断 / 跳过都要告知，不静默）。 */
    private fun showLinkRewrite(outcome: LinkRewriter.Outcome?) {
        if (outcome == null) return
        when {
            outcome.links > 0 && outcome.truncated > 0 -> _state.update {
                it.copy(
                    message = UiMessage(
                        UiText.of(
                            R.string.msg_links_updated_truncated,
                            outcome.files,
                            outcome.links,
                            outcome.truncated
                        )
                    )
                )
            }
            outcome.links > 0 -> _state.update {
                it.copy(
                    message = UiMessage(
                        UiText.of(R.string.msg_links_updated, outcome.files, outcome.links)
                    )
                )
            }
            outcome.truncated > 0 -> _state.update {
                it.copy(
                    message = UiMessage(
                        UiText.of(R.string.msg_links_truncated, outcome.truncated)
                    )
                )
            }
            outcome.skipped > 0 -> _state.update {
                it.copy(
                    message = UiMessage(UiText.of(R.string.msg_links_skipped, outcome.skipped))
                )
            }
        }
    }

    /** 目录移动展开为"目录内每篇旧路径 → 新路径"；文件移动原样返回。 */
    private fun expandMoves(pairs: List<Pair<String, String>>): Map<String, String> {
        if (pairs.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for ((oldPath, newPath) in pairs) {
            val src = File(oldPath)
            if (!src.isDirectory) {
                out[oldPath] = newPath
                continue
            }
            src.walkTopDown().filter { it.isFile }.forEach { file ->
                out[file.absolutePath] = newPath + file.absolutePath.removePrefix(src.absolutePath)
            }
        }
        return out
    }

    /**
     * 本地重命名后把改名同步到云端（MOVE + 基线路径重映射），避免下次同步
     * 把它当成“旧路径删除 + 新路径新增”而重传整个目录。
     * 后台执行、不阻塞列表刷新；未配置同步或失败时静默跳过（同步日志可查）。
     */
    private fun syncRemoteRename(oldAbsPath: String, newAbsPath: String) {
        val vault = currentSettings.vaultPath
        if (vault.isNullOrBlank()) return
        viewModelScope.launch {
            runCatching { syncEngine.applyRemoteRename(vault, oldAbsPath, newAbsPath) }
        }
    }

    /**
     * 文件变更（新建 / 改名 / 移动 / 删除）后调度一次防抖自动同步；
     * 未配置同步或未开启“保存后自动同步”时内部自动跳过。
     */
    private fun scheduleSaveSync() {
        viewModelScope.launch { runCatching { syncScheduler.scheduleSaveSync() } }
    }

    /**
     * 删除确认框前置查询：本文引用附件的统计。
     * 关闭「删除/移动提示附件」开关、目标为目录或未选仓库时返回 null，对话框维持原样、不走联动。
     */
    suspend fun referencedAttachmentsFor(node: FileNode): AttachmentRepository.ReferencedAttachments? {
        if (!currentSettings.attachmentPromptEnabled || node.isDirectory) return null
        val vault = currentSettings.vaultPath?.takeIf { it.isNotBlank() } ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { attachmentRepository.referencedByNote(File(vault), node.absolutePath) }.getOrNull()
        }
    }

    /**
     * 删除前的反链统计：直接读倒排表（O(1)/篇），索引未就绪时返回“未检查”而**不**触发全库扫描
     * （主页预热已覆盖绝大多数情况）。
     */
    fun deleteBacklinkImpact(paths: List<String>): DeleteImpact {
        val vault = currentSettings.vaultPath
        val ready = vault != null && linkIndex.isReadyFor(vault)
        if (!ready) return DeleteImpact(indexReady = false)
        return DeleteImpact(backlinks = paths.sumOf { linkIndex.backlinksOf(it).size }, indexReady = true)
    }

    /**
     * 删除：启用回收站时移入回收站（横幅可撤销恢复）；关闭时直接物理删除（设置页有警示确认）。
     * [alsoTrashAttachments] 为真时，把「仅本文引用」的附件同批移入回收站/删除，撤销时对整批恢复。
     * [exclusiveAttachments]：确认对话框已查过引用索引时直接传入（避免确认后再全库重扫），
     * 缺失时回退现场扫描。
     */
    fun delete(
        node: FileNode,
        alsoTrashAttachments: Boolean = false,
        exclusiveAttachments: List<File>? = null
    ) {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val toTrash = currentSettings.trashEnabled
            // 需联动的「仅本文引用」附件（勾选且开关开启、且为单篇笔记时）
            val attachFiles: List<File> = if (alsoTrashAttachments &&
                currentSettings.attachmentPromptEnabled && !node.isDirectory
            ) {
                exclusiveAttachments ?: withContext(Dispatchers.IO) {
                    runCatching {
                        attachmentRepository.referencedByNote(File(vault), node.absolutePath).exclusiveFiles
                    }.getOrDefault(emptyList())
                }
            } else emptyList()
            val batch = withContext(Dispatchers.IO) {
                val items = ArrayList<TrashItem>()
                var primaryOk: Boolean
                if (toTrash) {
                    val trashed = trashRepository.moveToTrash(vault, node.absolutePath)
                    if (trashed != null) items += trashed
                    primaryOk = trashed != null
                    attachFiles.forEach { f ->
                        trashRepository.moveToTrash(vault, f.absolutePath)?.let { items += it }
                    }
                } else {
                    primaryOk = vaultRepository.delete(node.absolutePath)
                    attachFiles.forEach { f -> runCatching { vaultRepository.delete(f.absolutePath) } }
                }
                primaryOk to items
            }
            val ok = batch.first
            val trashed = batch.second
            _state.update {
                it.copy(
                    message = when {
                        !ok -> UiMessage(UiText.of(R.string.msg_delete_failed))
                        toTrash -> UiMessage(
                            text = UiText.of(R.string.msg_moved_to_trash, node.name),
                            undo = undoRestoreFromTrash(vault, trashed)
                        )
                        else -> UiMessage(UiText.of(R.string.msg_deleted, node.name))
                    }
                )
            }
            if (ok) {
                vaultNameIndex.invalidate()
                // 保序重载：删除后其余条目保持原位（置顶记录不在此清理：撤销恢复后自动重新置顶，
                // 残留的已删除路径不会渲染，与收藏同一口径）
                reloadItems(pullRefresh = false, preserveOrder = true)
                scheduleSaveSync()
            }
        }
    }

    /** 撤销入口：把刚移入回收站的整批条目（笔记 + 联动附件）恢复到 Vault 原路径并刷新列表。 */
    private fun undoRestoreFromTrash(vault: String, items: List<TrashItem>): () -> Unit = {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { items.forEach { trashRepository.restore(vault, it) } }
            vaultNameIndex.invalidate()
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
        }
    }

    /**
     * 从系统分享 / 内容传送门传入的文本新建笔记：文件名为分享笔记默认名
     * （设置页可配，支持 `$日期变量$`），存入当前目录，成功后回调路径供直接进入编辑页。
     */
    fun createNoteFromShare(content: String, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            // 冷启动分享时设置可能尚未回流到 currentSettings：直接读一次最新快照，
            // 避免误报“未选择 Vault 目录”并丢失分享内容
            val snapshot = runCatching { settingsRepository.settings.first() }.getOrNull()
            val vault = snapshot?.vaultPath ?: currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            // 分享笔记默认保存文件夹：设置页可配置（相对 Vault 根），留空时存入当前目录
            val shareRel = snapshot?.shareFolder ?: currentSettings.shareFolder
            val dir = if (!shareRel.isNullOrBlank()) File(vault, shareRel).absolutePath
            else (_state.value.currentDir ?: vault)
            val createdPath = runCatching {
                withContext(Dispatchers.IO) {
                    val baseName = VaultRepository.resolveDateName(
                        snapshot?.shareNoteName ?: currentSettings.shareNoteName
                    )
                    val path = vaultRepository.uniqueNotePath(dir, baseName)
                    if (vaultRepository.createFile(path, content)) path else null
                }
            }.getOrNull()
            if (createdPath == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_share_note_failed))) }
                return@launch
            }
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
            onCreated(createdPath)
        }
    }

    /**
     * 从系统分享（ACTION_SEND，image 类型）新建图文笔记：先把图片按导入管线落到
     * 笔记同目录 `assets/`（受压缩开关控制，默认开），成功后写纯图片引用正文
     * （不带自动标题），失败则不创建笔记（不留孤儿笔记）；导入成功但写正文失败
     * 则回滚刚导入的图片。
     */
    fun createNoteFromSharedImage(uri: Uri, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val snapshot = runCatching { settingsRepository.settings.first() }.getOrNull()
            val vault = snapshot?.vaultPath ?: currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            // 与文本分享同一套目录解析（per-vault shareFolder，留空则当前目录）
            val shareRel = snapshot?.shareFolder ?: currentSettings.shareFolder
            val dir = if (!shareRel.isNullOrBlank()) File(vault, shareRel).absolutePath
            else (_state.value.currentDir ?: vault)
            val baseName = VaultRepository.resolveDateName(
                snapshot?.shareNoteName ?: currentSettings.shareNoteName
            )
            val noteFile = File(vaultRepository.uniqueNotePath(dir, baseName))
            val compress = snapshot?.imageCompressEnabled ?: currentSettings.imageCompressEnabled
            val media = withContext(Dispatchers.IO) {
                runCatching { imageImportRepository.import(uri, vault, noteFile, compress) }.getOrNull()
            }
            if (media == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.share_image_failed))) }
                return@launch
            }
            val body = "![](${media.link})\n"
            val createdPath = runCatching {
                withContext(Dispatchers.IO) {
                    if (vaultRepository.createFile(noteFile.absolutePath, body)) noteFile.absolutePath else null
                }
            }.getOrNull()
            if (createdPath == null) {
                // 正文写入失败：清理刚导入的图片，不留孤儿附件
                runCatching { withContext(Dispatchers.IO) { vaultRepository.delete(media.absolutePath) } }
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_share_note_failed))) }
                return@launch
            }
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
            onCreated(createdPath)
        }
    }

    /** 在当前目录新建笔记并回调绝对路径（用于直接进入编辑页）。 */
    fun createNote(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val dir = _state.value.currentDir ?: vault
            val createdPath = runCatching {
                withContext(Dispatchers.IO) {
                    // 名称支持日期变量（如 yyyyMMdd），用当前时间解析后生成唯一路径
                    val baseName = VaultRepository.resolveDateName(currentSettings.defaultNoteName)
                    val path = vaultRepository.uniqueNotePath(dir, baseName)
                    if (vaultRepository.createFile(path, "")) path else null
                }
            }.getOrNull()
            if (createdPath == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_note_create_failed))) }
                return@launch
            }
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
            onCreated(createdPath)
        }
    }

    /** 新建待办笔记（frontmatter 标记 note_type: task），成功后回调路径直接进入编辑页。 */
    fun createTaskNote(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val dir = _state.value.currentDir ?: vault
            val createdPath = runCatching {
                withContext(Dispatchers.IO) {
                    val baseName = VaultRepository.resolveDateName(currentSettings.defaultNoteName)
                    val path = vaultRepository.uniqueNotePath(dir, baseName)
                    if (vaultRepository.createFile(path, TASK_NOTE_TEMPLATE)) path else null
                }
            }.getOrNull()
            if (createdPath == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_note_create_failed))) }
                return@launch
            }
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
            onCreated(createdPath)
        }
    }

    /** 在当前目录新建文件夹并刷新列表（名称经 [VaultRepository.sanitizeEntryName] 清洗）。 */
    fun createFolder(input: String) {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val name = VaultRepository.sanitizeEntryName(input)
            if (name == null) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_invalid_name))) }
                return@launch
            }
            val dir = _state.value.currentDir ?: vault
            val target = File(dir, name)
            val ok = withContext(Dispatchers.IO) {
                !target.exists() && vaultRepository.createDirectory(target.absolutePath)
            }
            _state.update {
                it.copy(
                    message = if (ok) UiMessage(UiText.of(R.string.msg_folder_created, name))
                    else UiMessage(UiText.of(R.string.msg_folder_create_failed))
                )
            }
            if (ok) {
                // 保序重载：新文件夹入列，既有笔记保持原位
                reloadItems(pullRefresh = false, preserveOrder = true)
                scheduleSaveSync()
            }
        }
    }

    /**
     * 清除已展示的一次性提示。传入 [current] 时仅当仍是同一条才清除：
     * 横幅协程因离开页面被取消时于 finally 兜底消费本条，且不误清被替换的新提示。
     */
    fun consumeMessage(current: UiMessage? = null) {
        _state.update { s -> if (current == null || s.message == current) s.copy(message = null) else s }
    }

    private fun resolveNewName(node: FileNode, input: String): String? {
        val cleaned = VaultRepository.sanitizeEntryName(input) ?: return null
        if (node.isDirectory) return cleaned
        return VaultRepository.ensureMarkdownName(cleaned)
    }

    // ——————————————— 多选批量移动（整理笔记） ———————————————

    /** 长按条目：进入多选模式并选中该项。 */
    fun enterSelectMode(path: String) {
        _state.update { it.copy(selectMode = true, selectedPaths = setOf(path)) }
    }

    /** 多选模式下点击条目：切换选中；已无选中项时退出多选模式。 */
    fun toggleSelected(path: String) {
        _state.update { s ->
            if (!s.selectMode) return@update s
            val selected = if (path in s.selectedPaths) s.selectedPaths - path else s.selectedPaths + path
            s.copy(selectedPaths = selected, selectMode = selected.isNotEmpty())
        }
    }

    /** 退出多选模式。 */
    fun exitSelectMode() {
        _state.update { it.copy(selectMode = false, selectedPaths = emptySet(), mergeCandidates = null) }
    }

    /** 全选 / 取消全选当前列表。 */
    fun toggleSelectAll() {
        _state.update { s ->
            val all = s.items.map { it.node.absolutePath }.toSet()
            if (all.isNotEmpty() && s.selectedPaths.size >= all.size) {
                s.copy(selectedPaths = emptySet(), selectMode = false)
            } else {
                s.copy(selectMode = true, selectedPaths = all)
            }
        }
    }

    /**
     * 请求合并多选笔记：仅统计笔记（文件夹忽略），并校验数量在 2..[MAX_MERGE_NOTES] 之间；
     * 校验通过后按当前列表顺序给出候选路径，由界面弹出可调序的合并确认框。
     */
    fun requestMergeSelected() {
        val selected = _state.value.selectedPaths
        if (selected.isEmpty()) return
        val notes = _state.value.items
            .map { it.node }
            .filter { !it.isDirectory && it.isMarkdown && it.absolutePath in selected }
            .map { it.absolutePath }
        when {
            notes.size < 2 -> _state.update {
                it.copy(message = UiMessage(UiText.of(R.string.msg_merge_need_two)))
            }
            notes.size > MAX_MERGE_NOTES -> _state.update {
                it.copy(message = UiMessage(UiText.of(R.string.msg_merge_too_many, MAX_MERGE_NOTES)))
            }
            else -> _state.update { it.copy(mergeCandidates = notes) }
        }
    }

    /** 关闭合并排序对话框。 */
    fun dismissMergeDialog() {
        _state.update { it.copy(mergeCandidates = null) }
    }

    /**
     * 按 [orderedPaths] 顺序合并笔记：首篇作为主笔记保留，其余笔记去掉 frontmatter 后
     * 以 `---` 分隔线追加到首篇末尾；成功后把源笔记移入回收站（回收站关闭时物理删除）。
     * 合并后退出多选、保序刷新列表并调度自动同步。
     */
    fun mergeNotes(orderedPaths: List<String>) {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val paths = orderedPaths.distinct()
            when {
                paths.size < 2 -> {
                    _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_merge_need_two))) }
                    return@launch
                }
                paths.size > MAX_MERGE_NOTES -> {
                    _state.update {
                        it.copy(message = UiMessage(UiText.of(R.string.msg_merge_too_many, MAX_MERGE_NOTES)))
                    }
                    return@launch
                }
            }
            val toTrash = currentSettings.trashEnabled
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val first = paths.first()
                    val merged = buildString {
                        append(vaultRepository.readText(first).trimEnd())
                        paths.drop(1).forEach { path ->
                            val body = FrontmatterParser.strip(vaultRepository.readText(path)).trim()
                            if (body.isNotEmpty()) append("\n\n---\n\n").append(body)
                        }
                    }
                    vaultRepository.writeTextAtomically(first, merged)
                    var removeFailed = 0
                    paths.drop(1).forEach { path ->
                        val ok = if (toTrash) {
                            trashRepository.moveToTrash(vault, path) != null
                        } else {
                            vaultRepository.delete(path)
                        }
                        if (!ok) removeFailed++
                    }
                    removeFailed
                }
            }
            if (result.isFailure) {
                _state.update {
                    it.copy(
                        mergeCandidates = null,
                        message = UiMessage(UiText.of(R.string.msg_merge_failed))
                    )
                }
                return@launch
            }
            val removeFailed = result.getOrDefault(0)
            vaultNameIndex.invalidate()
            _state.update {
                it.copy(
                    mergeCandidates = null,
                    selectedPaths = emptySet(),
                    selectMode = false,
                    message = if (removeFailed > 0) {
                        UiMessage(UiText.of(R.string.msg_merge_partial, paths.size, removeFailed))
                    } else {
                        UiMessage(UiText.of(R.string.msg_merged, paths.size))
                    }
                )
            }
            reloadItems(pullRefresh = false, preserveOrder = true)
            scheduleSaveSync()
        }
    }

    /** 打开移动对话框前加载目标文件夹列表（重置到当前仓库；该仓库已加载则复用缓存）。 */
    fun loadMoveTargets() {
        val currentId = currentSettings.currentVaultId ?: return
        if (_state.value.moveTargetVaultId == currentId && _state.value.moveTargets != null) return
        loadMoveTargetsFor(currentId)
    }

    /** 切换移动对话框的目标仓库：[vaultId] 的目录树（递归全部子目录）装载完成后展示。 */
    fun loadMoveTargetsFor(vaultId: String) {
        val vault = currentSettings.vaults.firstOrNull { it.id == vaultId } ?: return
        if (_state.value.moveTargetVaultId == vaultId && _state.value.moveTargets != null) return
        _state.update { it.copy(moveTargetVaultId = vaultId, moveTargets = null) }
        viewModelScope.launch {
            val dirs = runCatching {
                withContext(Dispatchers.IO) { vaultRepository.listAllDirectories(vault.path) }
            }.getOrDefault(emptyList())
            // 防竞态：加载期间又切换了仓库（或对话框已重置）则丢弃本次结果
            _state.update { s ->
                if (s.moveTargetVaultId == vaultId) s.copy(moveTargets = dirs) else s
            }
        }
    }

    /**
     * 移动对话框内「新建文件夹」：在 [parentPath] 下创建（名称清洗 + 重名保护），
     * 成功后刷新目标仓库的目录树（组件随后把新目录作为移动目标回调）并调度保存同步。
     */
    suspend fun createMoveTargetFolder(parentPath: String, input: String): CreateFolderResult {
        val result = createVaultSubfolder(vaultRepository, parentPath, input)
        if (result is CreateFolderResult.Created) {
            val vaultId = _state.value.moveTargetVaultId
            val vault = currentSettings.vaults.firstOrNull { it.id == vaultId }
            if (vault != null) {
                val dirs = withContext(Dispatchers.IO) {
                    runCatching { vaultRepository.listAllDirectories(vault.path) }
                        .getOrDefault(emptyList())
                }
                _state.update { s ->
                    if (s.moveTargetVaultId == vaultId) s.copy(moveTargets = dirs) else s
                }
            }
            scheduleSaveSync()
        }
        return result
    }

    /**
     * 将选中的条目批量移动到 [targetDir]（逐个移动，重名跳过）；完成后退出多选并刷新。
     * 跨仓库移动：原收藏（含子孙路径）从当前仓库移除、跳过即时云端 MOVE，其余由常规同步兜底。
     */
    fun moveSelectedTo(targetDir: String) {
        viewModelScope.launch {
            val paths = _state.value.selectedPaths.toList()
            if (paths.isEmpty()) return@launch
            val crossVault = isCrossVaultMove(targetDir)
            var skipped = 0
            val movedPairs = mutableListOf<Pair<String, String>>()
            // 目录移动先展开为逐篇文件级映射（必须在移动前算：移动后旧目录已不存在）
            val planned = withContext(Dispatchers.IO) {
                paths.mapNotNull { src ->
                    val dst = File(targetDir, File(src).name).absolutePath
                    if (dst == src) null else src to dst
                }
            }
            val moves = if (crossVault) emptyMap() else withContext(Dispatchers.IO) {
                expandMoves(planned)
            }
            val plans = planLinkRewrites(moves)
            val moved = withContext(Dispatchers.IO) {
                var ok = 0
                for (src in paths) {
                    val name = File(src).name
                    val target = File(targetDir, name).absolutePath
                    if (target == src) {
                        skipped++ // 已在该目录：跳过且不计失败
                        continue
                    }
                    if (vaultRepository.rename(src, target)) {
                        ok++
                        movedPairs += src to target
                    }
                }
                ok
            }
            if (moved > 0) vaultNameIndex.invalidate()
            if (!crossVault && movedPairs.isNotEmpty()) {
                // 成功集合必须落到文件级：用成功的顶层条目前缀筛出对应的文件级旧路径
                val succeeded = moves.keys.filterTo(HashSet()) { old ->
                    movedPairs.any { (src, _) ->
                        old == src || old.startsWith("$src${File.separator}")
                    }
                }
                showLinkRewrite(applyLinkRewrites(plans, succeeded))
            }
            if (crossVault) {
                removeFavoriteTrees(movedPairs.map { it.first })
                removePinnedTrees(movedPairs.map { it.first })
            } else {
                movedPairs.forEach { (src, target) ->
                    migrateFavorite(src, target)
                    migratePinned(src, target)
                    migrateRecent(src, target)
                    syncRemoteRename(src, target)
                }
            }
            val failed = paths.size - moved - skipped
            _state.update {
                it.copy(
                    message = if (failed == 0) UiMessage(UiText.of(R.string.home_moved_count, moved))
                    else UiMessage(UiText.of(R.string.home_move_partial, moved, failed))
                )
            }
            exitSelectMode()
            // 保序重载：移动完成后剩余条目保持原位
            reloadItems(pullRefresh = false, preserveOrder = true)
            if (moved > 0) scheduleSaveSync()
        }
    }

    /**
     * 单条移动（条目三个点菜单入口）：把 [sourcePath] 移到 [targetDir]（可跨仓库）；
     * 同目录 / 目标重名时给出提示，成功后迁移收藏、同步改名并刷新列表。
     * 跨仓库移动：收藏从当前仓库移除、跳过即时云端 MOVE，其余由常规同步兜底。
     */
    fun moveTo(sourcePath: String, targetDir: String) {
        viewModelScope.launch {
            val src = File(sourcePath)
            if (File(targetDir).absolutePath == src.parentFile?.absolutePath) return@launch
            val target = File(targetDir, src.name).absolutePath
            // exists 为文件系统调用：放 IO 执行（外部存储上 stat 可能毫秒级）
            if (withContext(Dispatchers.IO) { File(target).exists() }) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_move_failed_exists))) }
                return@launch
            }
            val crossVault = isCrossVaultMove(targetDir)
            // 目录移动必须先展开成逐篇文件映射：改写计划与「成功集合」都以文件级路径为准
            val moves = if (crossVault) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) { expandMoves(listOf(sourcePath to target)) }
            }
            val plans = planLinkRewrites(moves)
            val ok = withContext(Dispatchers.IO) { vaultRepository.rename(sourcePath, target) }
            if (ok) {
                vaultNameIndex.invalidate()
                if (crossVault) {
                    removeFavoriteTrees(listOf(sourcePath))
                    removePinnedTrees(listOf(sourcePath))
                } else {
                    migrateFavorite(sourcePath, target)
                    migratePinned(sourcePath, target)
                    migrateRecent(sourcePath, target)
                }
                reloadItems(pullRefresh = false, preserveOrder = true)
                if (!crossVault) syncRemoteRename(sourcePath, target)
                scheduleSaveSync()
                _state.update {
                    it.copy(message = UiMessage(UiText.of(R.string.msg_moved_one, src.name)))
                }
                // 链接改写放在提示之后：命中时用「已更新 N 篇…」覆盖条目式提示
                if (!crossVault) showLinkRewrite(applyLinkRewrites(plans, moves.keys))
            } else {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.msg_move_failed))) }
            }
        }
    }

    /**
     * 复制一篇笔记到同目录（`原名_副本.md`，重名自动追加序号）：
     * 成功后刷新列表并提示新文件名，随后调度一次防抖自动同步（副本作为新增文件上传云端）。
     */
    fun copyNote(node: FileNode) {
        if (node.isDirectory) return
        viewModelScope.launch {
            val newPath = withContext(Dispatchers.IO) {
                vaultRepository.duplicateNote(node.absolutePath)
            }
            if (newPath == null) {
                _state.update {
                    it.copy(message = UiMessage(UiText.of(R.string.msg_duplicate_failed)))
                }
            } else {
                // 保序重载：副本置顶，其余条目保持原位
                reloadItems(pullRefresh = false, preserveOrder = true)
                _state.update {
                    it.copy(message = UiMessage(UiText.of(R.string.msg_duplicated, File(newPath).name)))
                }
                scheduleSaveSync()
            }
        }
    }

    /**
     * 发送笔记到通知栏：标题取列表显示名（去扩展名），摘要按列表页当前
     * `previewChars` 设置生成（复用预览缓存与列表完全一致）；通知点击跳转到该笔记。
     */
    fun sendToNotification(node: FileNode) {
        if (node.isDirectory) return
        viewModelScope.launch {
            val previewChars = currentSettings.previewChars
            val summary = withContext(Dispatchers.IO) { previewFor(node, previewChars) }
            val title = if (node.isMarkdown) node.name.substringBeforeLast('.') else node.name
            val ok = withContext(Dispatchers.IO) {
                noteNotifier.showNote(node.absolutePath, title, summary)
            }
            if (!ok) {
                _state.update {
                    it.copy(message = UiMessage(UiText.of(R.string.msg_notification_failed)))
                }
            }
        }
    }

    /**
     * 批量删除选中的条目：启用回收站时逐个移入（横幅可整体撤销恢复），
     * 否则物理删除；部分失败时报成功 / 失败数量，完成后退出多选并刷新。
     */
    fun deleteSelected() {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val paths = _state.value.selectedPaths.toList()
            if (paths.isEmpty()) return@launch
            val toTrash = currentSettings.trashEnabled
            val trashed = mutableListOf<TrashItem>()
            var done = 0
            withContext(Dispatchers.IO) {
                for (src in paths) {
                    if (toTrash) {
                        val item = trashRepository.moveToTrash(vault, src)
                        if (item != null) {
                            trashed += item
                            done++
                        }
                    } else if (vaultRepository.delete(src)) {
                        done++
                    }
                }
            }
            val failed = paths.size - done
            if (done > 0) vaultNameIndex.invalidate()
            _state.update {
                it.copy(
                    message = when {
                        failed > 0 && done > 0 ->
                            UiMessage(UiText.of(R.string.msg_delete_partial, done, failed))
                        failed > 0 -> UiMessage(UiText.of(R.string.msg_delete_failed))
                        toTrash -> UiMessage(
                            text = UiText.of(R.string.msg_moved_to_trash_count, done),
                            // 撤销批量删除：把本次移入回收站的条目全部恢复
                            undo = {
                                viewModelScope.launch {
                                    withContext(Dispatchers.IO) {
                                        trashed.forEach { trashRepository.restore(vault, it) }
                                    }
                                    vaultNameIndex.invalidate()
                                    // 撤销批量删除：恢复项置顶，其余条目保持原位
                                    reloadItems(pullRefresh = false, preserveOrder = true)
                                    scheduleSaveSync()
                                }
                            }
                        )
                        else -> UiMessage(UiText.of(R.string.msg_deleted_count, done))
                    }
                )
            }
            exitSelectMode()
            // 保序重载：删除后其余条目保持原位（置顶记录保留，撤销恢复后仍置顶）
            reloadItems(pullRefresh = false, preserveOrder = true)
            if (done > 0) scheduleSaveSync()
        }
    }

    // ——————————————— 收藏（仅本地，不参与同步） ———————————————

    /** 单条收藏 / 取消收藏（条目三个点菜单入口）；按相对路径记录，改名与移动后自动迁移。 */
    fun toggleFavorite(node: FileNode) {
        if (node.isDirectory) return
        val vault = currentSettings.vaultPath ?: return
        val rel = vaultRelative(vault, node.absolutePath) ?: return
        val adding = rel !in _state.value.favoritePaths
        viewModelScope.launch {
            if (adding) settingsRepository.addFavorite(rel)
            else settingsRepository.removeFavorite(rel)
            _state.update {
                it.copy(
                    // 收藏 / 取消收藏均可撤销：横幅右侧「撤销」执行反向操作
                    message = UiMessage(
                        text = if (adding) UiText.of(R.string.msg_favorited, node.name)
                        else UiText.of(R.string.msg_unfavorited, node.name),
                        undo = {
                            viewModelScope.launch {
                                if (adding) settingsRepository.removeFavorite(rel)
                                else settingsRepository.addFavorite(rel)
                            }
                        }
                    )
                )
            }
        }
    }

    // ——————————————— 置顶（仅本地，不参与同步；仅在所在文件夹列表生效） ———————————————

    /**
     * 单条置顶 / 取消置顶（条目三个点菜单入口）：按相对路径记录，改名与移动后自动迁移。
     * 置顶只在笔记所在文件夹的列表中生效：列表装配时切分到最前（文件夹之上），
     * 普通区不再出现该条目（不重复显示）。
     */
    fun togglePin(node: FileNode) {
        if (node.isDirectory) return
        val vault = currentSettings.vaultPath ?: return
        val rel = vaultRelative(vault, node.absolutePath) ?: return
        val adding = rel !in currentSettings.pinnedPaths
        viewModelScope.launch {
            if (adding) settingsRepository.addPin(rel)
            else settingsRepository.removePin(rel)
            _state.update {
                it.copy(
                    // 置顶 / 取消置顶均可撤销：横幅右侧「撤销」执行反向操作
                    message = UiMessage(
                        text = if (adding) UiText.of(R.string.msg_pinned, node.name)
                        else UiText.of(R.string.msg_unpinned, node.name),
                        undo = {
                            viewModelScope.launch {
                                if (adding) settingsRepository.removePin(rel)
                                else settingsRepository.addPin(rel)
                            }
                        }
                    )
                )
            }
        }
    }

    /** 多选批量收藏（跳过文件夹）；完成后退出多选并提示数量。 */
    fun favoriteSelected() {
        viewModelScope.launch {
            val vault = currentSettings.vaultPath
            if (vault.isNullOrBlank()) {
                _state.update { it.copy(message = UiMessage(UiText.of(R.string.home_no_vault))) }
                return@launch
            }
            val selected = _state.value.selectedPaths
            val rels = withContext(Dispatchers.IO) {
                selected.filter { File(it).isFile }
                    .mapNotNull { vaultRelative(vault, it) }
                    .toSet()
            }
            if (rels.isEmpty()) return@launch
            settingsRepository.addFavorites(rels)
            _state.update {
                it.copy(
                    message = UiMessage(
                        text = UiText.of(R.string.msg_favorited_count, rels.size),
                        // 撤销批量收藏：只移除本次新增的路径，保留原有收藏
                        undo = {
                            viewModelScope.launch {
                                settingsRepository.setFavorites(_state.value.favoritePaths - rels)
                            }
                        }
                    )
                )
            }
            exitSelectMode()
        }
    }

    /**
     * 应用内改名 / 移动后迁移收藏记录：文件本身与其子孙目录内的收藏一并迁移，
     * 保证收藏始终指向原始文档（未涉及收藏时不做任何事）。
     */
    private suspend fun migrateFavorite(oldAbsPath: String, newAbsPath: String) {
        val vault = currentSettings.vaultPath ?: return
        val oldRel = vaultRelative(vault, oldAbsPath) ?: return
        val newRel = vaultRelative(vault, newAbsPath) ?: return
        val favorites = _state.value.favoritePaths
        val migrated = favorites.map { rel ->
            when {
                rel == oldRel -> newRel
                rel.startsWith("$oldRel/") -> newRel + rel.removePrefix(oldRel)
                else -> rel
            }
        }.toSet()
        if (migrated != favorites) runCatching { settingsRepository.setFavorites(migrated) }
    }

    /**
     * 应用内改名 / 移动后迁移置顶记录：文件本身与其子孙目录内的置顶一并迁移，
     * 保证置顶始终指向原始文档（未涉及置顶时不做任何事）。
     */
    private suspend fun migratePinned(oldAbsPath: String, newAbsPath: String) {
        val vault = currentSettings.vaultPath ?: return
        val oldRel = vaultRelative(vault, oldAbsPath) ?: return
        val newRel = vaultRelative(vault, newAbsPath) ?: return
        val pinned = currentSettings.pinnedPaths
        val migrated = pinned.map { rel ->
            when {
                rel == oldRel -> newRel
                rel.startsWith("$oldRel/") -> newRel + rel.removePrefix(oldRel)
                else -> rel
            }
        }.toSet()
        if (migrated != pinned) runCatching { settingsRepository.setPinnedPaths(migrated) }
    }

    /**
     * 应用内改名 / 移动后迁移最近查看记录：文件本身与其子孙目录内的记录一并迁移，
     * 保证记录始终指向原始文档（未涉及记录时不做任何事）。
     */
    private suspend fun migrateRecent(oldAbsPath: String, newAbsPath: String) {
        val vault = currentSettings.vaultPath ?: return
        val oldRel = vaultRelative(vault, oldAbsPath) ?: return
        val newRel = vaultRelative(vault, newAbsPath) ?: return
        val recents = currentSettings.recentPaths
        val migrated = recents.map { rel ->
            when {
                rel == oldRel -> newRel
                rel.startsWith("$oldRel/") -> newRel + rel.removePrefix(oldRel)
                else -> rel
            }
        }
        if (migrated != recents) runCatching { settingsRepository.setRecentPaths(migrated) }
    }

    /** 目标目录是否在当前仓库之外（跨仓库移动判定）。 */
    private fun isCrossVaultMove(targetDir: String): Boolean {
        val current = currentSettings.vaultPath?.trimEnd('/') ?: return false
        val target = File(targetDir).absolutePath.trimEnd('/')
        return target != current && !target.startsWith("$current/")
    }

    /** 从当前仓库收藏集移除若干路径及其子孙（跨仓库移动后清理；未涉及收藏时不写盘）。 */
    private suspend fun removeFavoriteTrees(absPaths: List<String>) {
        val vault = currentSettings.vaultPath ?: return
        val rels = absPaths.mapNotNull { vaultRelative(vault, it) }.toSet()
        if (rels.isEmpty()) return
        val favorites = _state.value.favoritePaths
        val remaining = favorites
            .filterNot { rel -> rels.any { r -> rel == r || rel.startsWith("$r/") } }
            .toSet()
        if (remaining != favorites) runCatching { settingsRepository.setFavorites(remaining) }
    }

    /** 从当前仓库置顶集移除若干路径及其子孙（跨仓库移动后清理；未涉及置顶时不写盘）。
     *  删除不清理：残留路径不会渲染，且保留撤销删除后的置顶状态。 */
    private suspend fun removePinnedTrees(absPaths: List<String>) {
        val vault = currentSettings.vaultPath ?: return
        val rels = absPaths.mapNotNull { vaultRelative(vault, it) }.toSet()
        if (rels.isEmpty()) return
        val pinned = currentSettings.pinnedPaths
        val remaining = pinned
            .filterNot { rel -> rels.any { r -> rel == r || rel.startsWith("$r/") } }
            .toSet()
        if (remaining != pinned) runCatching { settingsRepository.setPinnedPaths(remaining) }
    }

    /** 绝对路径 → Vault 根相对路径（不在 Vault 内返回 null）。 */
    private fun vaultRelative(vault: String, absPath: String): String? {
        val prefix = vault.trimEnd('/') + "/"
        if (!absPath.startsWith(prefix)) return null
        return absPath.removePrefix(prefix)
    }

    /**
     * 重载当前目录列表。[keepLoadedNotes] 为 true（默认）时首批至少装载已显示的
     * 笔记数：从阅读页返回、增删改刷新等场景下列表长度不缩回首批，返回时滚动位置
     * 恢复的 index 不越界（越界会被 LazyListState clamp 造成位置漂移）；
     * 目录切换（enterDir / navigateUp / 换仓库）须显式传 false，从首批重新装载。
     * [preserveOrder] 为 true 时按上次显示顺序排列（内容仍取最新）：编辑返回、
     * 增删改后条目不跳位；下拉刷新 / 切目录 / 改排序保持 false，按最新排序重排。
     */
    private fun reloadItems(
        pullRefresh: Boolean,
        keepLoadedNotes: Boolean = true,
        preserveOrder: Boolean = false
    ) {
        val vault = currentSettings.vaultPath ?: return
        loadJob?.cancel()
        loadMoreJob?.cancel()
        listingGeneration++
        val generation = listingGeneration
        loadJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    loading = !pullRefresh && it.items.isEmpty(),
                    refreshing = pullRefresh,
                    error = null,
                    // 目录 / 偏好变化：选择状态可能指向已失效条目，一并重置
                    selectMode = false,
                    selectedPaths = emptySet(),
                    mergeCandidates = null,
                    moveTargets = null,
                    moveTargetVaultId = null
                )
            }
            val dir = _state.value.currentDir ?: vault
            // 当前列表已装载的笔记数（文件夹不计），作为首批装载下限
            val keepNotes = if (keepLoadedNotes) _state.value.items.count { !it.node.isDirectory } else 0
            // 保序重载：装载前取同目录快照（装载期间快照被重建也不影响本次）
            val keepOrder = if (preserveOrder && dir == orderSnapshotDir) orderSnapshot else null
            val result = runCatching {
                withContext(Dispatchers.IO) { loadListing(dir, vault, keepNotes, keepOrder) }
            }
            if (generation != listingGeneration) return@launch
            result.fold(
                onSuccess = { page ->
                    pendingNotes = page.pending
                    // 记录本页笔记最新显示顺序：作为下一次保序重载的基准
                    orderSnapshotDir = dir
                    orderSnapshot = page.orderedNotePaths
                    _state.update { s ->
                        s.copy(
                            items = page.items,
                            loading = false,
                            refreshing = false,
                            error = null,
                            hasMore = page.pending.isNotEmpty()
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = e.toUiText(R.string.msg_list_load_failed)
                        )
                    }
                }
            )
        }
    }

    /**
     * 滚动接近列表末尾时加载下一批：为后续笔记读取预览后追加到列表。
     * 仅追加不改动已显示条目，避免已渲染内容闪动与滚动位置跳动。
     */
    fun loadMore() {
        val remaining = pendingNotes
        if (remaining.isEmpty() || loadMoreJob?.isActive == true) return
        val generation = listingGeneration
        loadMoreJob = viewModelScope.launch {
            val batch = remaining.take(PAGE_SIZE)
            val previewChars = currentSettings.previewChars
            val newItems = withContext(Dispatchers.IO) {
                batch.map { node ->
                    NoteListItem(
                        node = node,
                        preview = previewFor(node, previewChars)
                    )
                }
            }
            if (generation != listingGeneration) return@launch
            pendingNotes = remaining.drop(PAGE_SIZE)
            _state.update { s ->
                s.copy(items = s.items + newItems, hasMore = pendingNotes.isNotEmpty())
            }
        }
    }

    /**
     * 一页列表数据：已就绪条目（文件夹 + 首批笔记）+ 尚未装载预览的后续笔记 +
     * 全量笔记显示顺序（含待装载，作为下一次保序重载的基准快照）。
     */
    private data class ListingPage(
        val items: List<NoteListItem>,
        val pending: List<FileNode>,
        val orderedNotePaths: List<String>
    )

    /**
     * 列表分批装载：文件夹无需预览，全部立即包含；笔记按 [PAGE_SIZE] 逐批读取预览，
     * 首批就绪即提交 UI（首屏等待只与首批相关），其余由 [loadMore] 追加。
     * 列目录 / 首批预览两路并行读取，缩短首屏等待；
     * 预览读取走 [previewFor] 内存缓存，未变化文件不重读、往返目录零等待。
     * [minNoteCount]：首批至少装载的笔记数（同目录重载时传已显示数量，列表不缩水）。
     * [keepOrder]：非空时按该顺序（上次显示顺序）排列笔记，内容取最新（保序重载）。
     * 置顶笔记（[AppSettings.pinnedPaths] 命中）切分到列表最前（文件夹之上）且不参与
     * 分页，普通区不再包含该条目。
     */
    private suspend fun loadListing(
        dirPath: String,
        vaultPath: String,
        minNoteCount: Int = 0,
        keepOrder: List<String>? = null
    ): ListingPage = coroutineScope {
        val nodesAsync = async(Dispatchers.IO) { vaultRepository.listChildren(dirPath, vaultPath) }
        val nodes = nodesAsync.await()
        // 单趟分区：文件夹与笔记各自归类，之后只对需要排序的段排序
        val folders = ArrayList<FileNode>(nodes.size)
        val noteNodes = ArrayList<FileNode>(nodes.size)
        nodes.forEach { node ->
            if (node.isDirectory) folders += node else if (node.isMarkdown) noteNodes += node
        }
        folders.sortWith(NAME_ORDER)
        val sorted = sortNotes(noteNodes, currentSettings.sortOrder)
        val notes = if (keepOrder != null) applyOrderSnapshot(sorted, keepOrder) else sorted
        // 置顶切分：仅按相对路径命中（笔记只会出现在其父目录列表，故天然限定在所在文件夹）
        val (pinnedNotes, restNotes) = splitPinnedNotes(notes, currentSettings.pinnedPaths)
        val previewChars = currentSettings.previewChars
        val firstCount = maxOf(PAGE_SIZE, minNoteCount)
        val firstBatch = restNotes.take(firstCount)
        // 首批预览并行读取（单文件为小字节读，并行显著缩短首屏等待；awaitAll 保序）
        val firstItems = firstBatch
            .map { node ->
                async(Dispatchers.IO) {
                    NoteListItem(
                        node = node,
                        preview = previewFor(node, previewChars)
                    )
                }
            }
            .awaitAll()
        // 置顶项恒进首批（数量通常极少），同样并行读预览后置于列表最前
        val pinnedItems = pinnedNotes
            .map { node ->
                async(Dispatchers.IO) {
                    NoteListItem(
                        node = node,
                        preview = previewFor(node, previewChars)
                    )
                }
            }
            .awaitAll()
        val items = pinnedItems + folders.map { NoteListItem(it) } + firstItems
        val ordered = (pinnedNotes + restNotes).map { it.absolutePath }
        ListingPage(items, restNotes.drop(firstCount), ordered)
    }

    /**
     * 按 [snapshot]（上次显示顺序）重排最新排序结果 [sorted]：仍存在的笔记保持快照
     * 相对顺序（标题 / 时间 / 预览均为最新），新出现（快照中无）的笔记按最新排序置顶。
     */
    private fun applyOrderSnapshot(sorted: List<FileNode>, snapshot: List<String>): List<FileNode> {
        val byPath = HashMap<String, FileNode>(sorted.size * 2)
        sorted.forEach { byPath[it.absolutePath] = it }
        val kept = ArrayList<FileNode>(snapshot.size)
        val known = HashSet<String>(snapshot.size * 2)
        snapshot.forEach { path ->
            if (known.add(path)) byPath[path]?.let { kept += it }
        }
        val newcomers = ArrayList<FileNode>(sorted.size)
        sorted.forEach { if (it.absolutePath !in known) newcomers += it }
        return newcomers + kept
    }

    /** 预览缓存条目：文件 mtime 未变即可复用。 */
    private data class CachedPreview(val lastModified: Long, val preview: String)

    /**
     * 预览读取：命中缓存（mtime 未变）直接复用，否则读盘并写回缓存；
     * 读取为空（无正文 / 失败）时不缓存，下次仍会重试。
     */
    private fun previewFor(node: FileNode, previewChars: Int): String {
        val cached = previewCache[node.absolutePath]
        if (cached != null && cached.lastModified == node.lastModified) return cached.preview
        val preview = vaultRepository.readPreview(node.absolutePath, previewChars)
        if (preview.isNotEmpty()) {
            // 超限由 LRU 自动逐出最久未访问条目（不再清空整表）
            previewCache[node.absolutePath] = CachedPreview(node.lastModified, preview)
        }
        return preview
    }

    private fun sortNotes(notes: List<FileNode>, order: NoteSortOrder): List<FileNode> = when (order) {
        NoteSortOrder.MODIFIED_DESC -> notes.sortedByDescending { it.lastModified }
        NoteSortOrder.MODIFIED_ASC -> notes.sortedBy { it.lastModified }
        NoteSortOrder.NAME_ASC -> notes.sortedWith(NAME_ORDER)
        NoteSortOrder.NAME_DESC -> notes.sortedWith(NAME_ORDER.reversed())
    }

    private companion object {
        /**
         * 名称排序：用平台大小写不敏感比较器，避免每次比较都 `name.lowercase()` 分配新字符串。
         * 与旧实现的差异仅在“名称只差大小写”时（比较器视为相等，保持稳定排序原序）。
         */
        val NAME_ORDER: Comparator<FileNode> = compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }

        /** 预览缓存上限：超过后按访问序逐出最旧条目（LRU），控制内存占用。 */
        const val PREVIEW_CACHE_LIMIT = 2000

        /** 列表每批装载的笔记数：首屏只读首批预览，其余滚动到底自动加载。 */
        const val PAGE_SIZE = 60

        /** 新建待办笔记的初始内容：frontmatter 标记 note_type: task，预览页进入待办清单模式。 */
        const val TASK_NOTE_TEMPLATE = "---\nnote_type: task\n---\n"

        /** 单次合并笔记的数量上限。 */
        const val MAX_MERGE_NOTES = 10
    }
}
