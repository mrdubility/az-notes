package com.az.notes.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.az.notes.R
import com.az.notes.data.media.AttachmentRepository
import com.az.notes.domain.model.FileNode
import java.io.File

/**
 * 主页对话框与小工具：删除确认 / 新建文件夹 / 重命名输入框初始值。
 * 自 HomeScreen 拆分独立文件（纯 UI，逻辑不变）。
 */

@Composable
internal fun DeleteDialog(
    node: FileNode,
    referenced: AttachmentRepository.ReferencedAttachments?,
    backlinkImpact: com.az.notes.ui.notes.DeleteImpact?,
    onDismiss: () -> Unit,
    onConfirm: (alsoTrashAttachments: Boolean) -> Unit
) {
    // 仅当存在「只被本文引用」的图片时才允许勾选联动清理；默认勾选，删除笔记时一并清理独占图片
    var trashAttachments by remember { mutableStateOf(true) }
    val hasExclusive = referenced?.hasExclusive == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_delete)) },
        text = {
            Column {
                Text(
                    if (node.isDirectory) {
                        stringResource(R.string.delete_folder_message, node.name)
                    } else {
                        stringResource(R.string.delete_note_message, node.name)
                    }
                )
                // 反链提示（只告知不阻断）：索引未就绪时明确说“未检查”，不制造假安全
                if (backlinkImpact != null && !backlinkImpact.indexReady) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.delete_note_backlinks_unknown),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (backlinkImpact != null && backlinkImpact.backlinks > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.delete_note_backlinks,
                            backlinkImpact.backlinks
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (referenced != null && referenced.total > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.delete_note_attachments,
                            referenced.total,
                            referenced.exclusiveCount
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (hasExclusive) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clickable { trashAttachments = !trashAttachments }
                                .height(44.dp)
                        ) {
                            Checkbox(
                                checked = trashAttachments,
                                onCheckedChange = { trashAttachments = it }
                            )
                            Text(stringResource(R.string.delete_note_trash_attachments))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(hasExclusive && trashAttachments) }) {
                Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

/** 新建文件夹对话框（在当前目录创建；名称清洗由 ViewModel 负责）。 */
@Composable
internal fun NewFolderDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_new_folder)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text(stringResource(R.string.rename_hint)) }
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

/** 重命名输入框初始值：笔记显示不含扩展名的名称。 */
internal fun editableName(node: FileNode): String =
    if (node.isMarkdown) node.name.substringBeforeLast('.') else node.name

/**
 * 合并笔记对话框：展示选中的笔记（显示名），可用上下按钮调整顺序；
 * 第 1 篇为主笔记，其余按顺序追加到其末尾，确认后由 ViewModel 执行合并。
 */
@Composable
internal fun MergeNotesDialog(
    paths: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    var order by remember(paths) { mutableStateOf(paths) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_merge_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.home_merge_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    itemsIndexed(order, key = { _, path -> path }) { index, path ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${index + 1}.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = File(path).name.substringBeforeLast('.'),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                enabled = index > 0,
                                onClick = {
                                    order = order.toMutableList().apply {
                                        val item = removeAt(index)
                                        add(index - 1, item)
                                    }
                                }
                            ) {
                                Icon(
                                    Icons.Outlined.ExpandLess,
                                    stringResource(R.string.home_merge_move_up)
                                )
                            }
                            IconButton(
                                enabled = index < order.lastIndex,
                                onClick = {
                                    order = order.toMutableList().apply {
                                        val item = removeAt(index)
                                        add(index + 1, item)
                                    }
                                }
                            ) {
                                Icon(
                                    Icons.Outlined.ExpandMore,
                                    stringResource(R.string.home_merge_move_down)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(order) }) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
