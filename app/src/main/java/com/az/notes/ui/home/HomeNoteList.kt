package com.az.notes.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.VerticalAlignTop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.az.notes.R
import com.az.notes.domain.model.FileNode
import com.az.notes.ui.common.formatDateTimeSeconds
import com.az.notes.ui.common.resolve
import com.az.notes.ui.notes.NoteListItem
import com.az.notes.ui.notes.NotesUiState

/**
 * 主页笔记列表内容：下拉刷新（搜索态禁用）+ 卡片列表（文件夹在前，笔记随后）；
 * 滚动接近末尾自动加载下一批；搜索输入为空时展示搜索历史（可单条删除 / 全部清空）。
 * 自 HomeScreen 拆分独立文件（纯 UI，逻辑不变）；列表滚动状态由调用方持有
 * （[listState] 提升至 HomeScreen，供新建浮层的滚动隐藏 / 出现监听复用）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotesListContent(
    state: NotesUiState,
    searchActive: Boolean,
    listState: LazyListState,
    searchHistory: List<String>,
    modifier: Modifier = Modifier,
    onOpen: (NoteListItem) -> Unit,
    onRename: (NoteListItem) -> Unit,
    onDelete: (NoteListItem) -> Unit,
    onRefresh: () -> Unit,
    onLongPress: (NoteListItem) -> Unit,
    onToggleSelect: (NoteListItem) -> Unit,
    onToggleFavorite: (NoteListItem) -> Unit,
    onTogglePin: (NoteListItem) -> Unit,
    onMove: (NoteListItem) -> Unit,
    onDuplicate: (NoteListItem) -> Unit,
    onSendToNotification: (NoteListItem) -> Unit,
    onSearchHistorySelect: (String) -> Unit,
    onSearchHistoryRemove: (String) -> Unit,
    onSearchHistoryClear: () -> Unit,
    onLoadMore: () -> Unit
) {
    val visible = if (searchActive) state.searchResults else state.items
    // 滚动接近末尾（距底 5 项）且有未装载批次时自动加载下一批；快照闭包经
    // rememberUpdatedState 读取最新值，避免捕获旧状态；搜索结果一次性返回、不分页
    val currentHasMore by rememberUpdatedState(state.hasMore)
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(listState, searchActive) {
        if (searchActive) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.collect { (last, total) ->
            if (currentHasMore && total > 0 && last >= total - 5) currentOnLoadMore()
        }
    }

    Box(modifier) {
        when {
            state.loading && visible.isEmpty() -> {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
            state.error != null && visible.isEmpty() && !searchActive -> {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = state.error?.resolve().orEmpty(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.tree_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            else -> {
                RefreshContainer(
                    enabled = !searchActive,
                    isRefreshing = state.refreshing,
                    onRefresh = onRefresh,
                    modifier = Modifier.fillMaxSize()
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when {
                            searchActive && state.searching && visible.isEmpty() -> {
                                item {
                                    Box(Modifier.fillParentMaxWidth().padding(top = 48.dp)) {
                                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                                    }
                                }
                            }
                            // 搜索输入为空：展示搜索历史（可单条删除 / 全部清空）；无历史时不占位
                            searchActive && state.searchQuery.isBlank() && searchHistory.isNotEmpty() -> {
                                item(key = "search_history_header") {
                                    SearchHistoryHeader(onClear = onSearchHistoryClear)
                                }
                                items(searchHistory, key = { "search_history_item_$it" }) { query ->
                                    SearchHistoryRow(
                                        query = query,
                                        onClick = { onSearchHistorySelect(query) },
                                        onRemove = { onSearchHistoryRemove(query) }
                                    )
                                }
                            }
                            searchActive && state.searchQuery.isBlank() -> Unit
                            searchActive && visible.isEmpty() -> {
                                item { ListHint(stringResource(R.string.home_search_empty)) }
                            }
                            !searchActive && visible.isEmpty() -> {
                                item { ListHint(stringResource(R.string.tree_empty)) }
                            }
                        }
                        items(visible, key = { it.node.absolutePath }) { item ->
                            NoteRow(
                                item = item,
                                selectMode = state.selectMode,
                                selected = item.node.absolutePath in state.selectedPaths,
                                isFavorite = item.node.relativePath in state.favoritePaths,
                                isPinned = item.node.relativePath in state.pinnedPaths,
                                onClick = {
                                    if (state.selectMode) onToggleSelect(item) else onOpen(item)
                                },
                                onLongPress = {
                                    if (state.selectMode) onToggleSelect(item) else onLongPress(item)
                                },
                                onRename = { onRename(item) },
                                onDelete = { onDelete(item) },
                                onToggleFavorite = { onToggleFavorite(item) },
                                onTogglePin = { onTogglePin(item) },
                                onMove = { onMove(item) },
                                onDuplicate = { onDuplicate(item) },
                                onSendToNotification = { onSendToNotification(item) }
                            )
                        }
                        // 后续批次装载指示（滚动到底自动触发）
                        if (!searchActive && state.hasMore) {
                            item(key = "load_more_indicator") {
                                Box(
                                    modifier = Modifier.fillParentMaxWidth().padding(vertical = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ListHint(text: String) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

/** 搜索历史分组头：标题 + 「清空」（仅在搜索输入为空且存在历史时展示）。 */
@Composable
private fun SearchHistoryHeader(onClear: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, top = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.home_search_history),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onClear) {
            Text(stringResource(R.string.home_search_history_clear))
        }
    }
}

/** 单条搜索历史：点击重新搜索；右侧 × 删除该条。 */
@Composable
private fun SearchHistoryRow(query: String, onClick: () -> Unit, onRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 4.dp, top = 2.dp, bottom = 2.dp)
    ) {
        Icon(
            imageVector = Icons.Outlined.History,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = query,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.home_search_history_remove),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** 命中区间加底色（标题与正文预览共用；区间越界时自动截断）。 */
@Composable
private fun highlighted(text: String, ranges: List<IntRange>): AnnotatedString {
    if (ranges.isEmpty()) return AnnotatedString(text)
    val background = MaterialTheme.colorScheme.tertiaryContainer
    val foreground = MaterialTheme.colorScheme.onTertiaryContainer
    return buildAnnotatedString {
        append(text)
        ranges.forEach { range ->
            val start = range.first.coerceIn(0, text.length)
            val end = (range.last + 1).coerceIn(0, text.length)
            if (end > start) {
                addStyle(
                    SpanStyle(
                        background = background,
                        color = foreground,
                        fontWeight = FontWeight.SemiBold
                    ),
                    start,
                    end
                )
            }
        }
    }
}

/** 单条：文件夹 → 图标 + 名称；笔记 → 日期 / 标题 + ⋮ / 正文预览；多选模式：选中高亮 + 勾选指示（仅选中显示）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteRow(
    item: NoteListItem,
    selectMode: Boolean,
    selected: Boolean,
    isFavorite: Boolean,
    isPinned: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onToggleFavorite: () -> Unit,
    onTogglePin: () -> Unit,
    onMove: () -> Unit,
    onDuplicate: () -> Unit,
    onSendToNotification: () -> Unit
) {
    val node = item.node
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLow
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongPress)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        if (node.isDirectory) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Folder,
                    contentDescription = stringResource(R.string.home_folder),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (selectMode) {
                    SelectIndicator(selected)
                } else {
                    // 文件夹同样提供重命名 / 移动 / 删除入口（改名与移动由云端 MOVE 同步）
                    NoteMoreButton(
                        isFavorite = false,
                        isPinned = false,
                        onToggleFavorite = null,
                        onTogglePin = null,
                        onRename = onRename,
                        onDuplicate = null,
                        onSendToNotification = null,
                        onMove = onMove,
                        onDelete = onDelete
                    )
                }
            }
        } else {
            Text(
                text = formatDateTimeSeconds(node.lastModified),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (item.highlightInTitle) {
                        highlighted(displayTitle(node), item.highlight)
                    } else {
                        AnnotatedString(displayTitle(node))
                    },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (isPinned) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Outlined.VerticalAlignTop,
                        contentDescription = stringResource(R.string.home_pinned),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                if (isFavorite) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = stringResource(R.string.action_unfavorite),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                if (selectMode) {
                    SelectIndicator(selected)
                } else {
                    NoteMoreButton(
                        isFavorite = isFavorite,
                        isPinned = isPinned,
                        onToggleFavorite = onToggleFavorite,
                        onTogglePin = onTogglePin,
                        onRename = onRename,
                        onDuplicate = onDuplicate,
                        onSendToNotification = onSendToNotification,
                        onMove = onMove,
                        onDelete = onDelete
                    )
                }
            }
            if (item.preview.isNotEmpty()) {
                Text(
                    text = if (item.highlightInTitle) {
                        AnnotatedString(item.preview)
                    } else {
                        highlighted(item.preview, item.highlight)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }
            item.subtitle?.let { dir ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = dir,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 多选模式选中指示：仅选中时显示实心勾，未选中透明占位（保持布局稳定）。 */
@Composable
private fun SelectIndicator(selected: Boolean) {
    Icon(
        imageVector = Icons.Filled.Check,
        contentDescription = null,
        tint = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        modifier = Modifier.padding(12.dp)
    )
}

/**
 * ⋮ 按钮：点击在按钮旁弹出浮层菜单（收藏 / 置顶 / 重命名 / 复制 / 发送到通知栏 / 移动 / 删除），
 * 替代底部弹窗以便单手操作；文件夹不显示收藏、置顶、复制与发送到通知栏项
 * （[onToggleFavorite] / [onTogglePin] / [onDuplicate] / [onSendToNotification] 为 null）。
 */
@Composable
private fun NoteMoreButton(
    isFavorite: Boolean,
    isPinned: Boolean,
    onToggleFavorite: (() -> Unit)?,
    onTogglePin: (() -> Unit)?,
    onRename: () -> Unit,
    onDuplicate: (() -> Unit)?,
    onSendToNotification: (() -> Unit)?,
    onMove: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menuOpen = true }) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.action_more),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false }
        ) {
            onToggleFavorite?.let { toggle ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (isFavorite) R.string.action_unfavorite else R.string.action_favorite
                            )
                        )
                    },
                    leadingIcon = {
                        Icon(
                            if (isFavorite) Icons.Filled.Star else Icons.Outlined.Star,
                            null
                        )
                    },
                    onClick = {
                        menuOpen = false
                        toggle()
                    }
                )
            }
            onTogglePin?.let { toggle ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(if (isPinned) R.string.action_unpin else R.string.action_pin)
                        )
                    },
                    leadingIcon = { Icon(Icons.Outlined.VerticalAlignTop, null) },
                    onClick = {
                        menuOpen = false
                        toggle()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_rename)) },
                leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                onClick = {
                    menuOpen = false
                    onRename()
                }
            )
            onDuplicate?.let { duplicate ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_duplicate)) },
                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                    onClick = {
                        menuOpen = false
                        duplicate()
                    }
                )
            }
            onSendToNotification?.let { send ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_send_to_notification)) },
                    leadingIcon = { Icon(Icons.Outlined.NotificationsNone, null) },
                    onClick = {
                        menuOpen = false
                        send()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_select_move)) },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                onClick = {
                    menuOpen = false
                    onMove()
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_delete)) },
                leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                onClick = {
                    menuOpen = false
                    onDelete()
                }
            )
        }
    }
}

/** 列表展示标题：笔记去掉 .md 扩展名。 */
private fun displayTitle(node: FileNode): String =
    if (node.isMarkdown) node.name.substringBeforeLast('.') else node.name

/**
 * 列表下拉刷新容器（Material3 PullToRefreshBox 薄封装）：
 * [enabled] = false 时经 [Box] 直接透传内容（不安装刷新手势，供搜索态等场景使用）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RefreshContainer(
    enabled: Boolean,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    if (enabled) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier
        ) {
            content()
        }
    } else {
        Box(modifier) { content() }
    }
}
