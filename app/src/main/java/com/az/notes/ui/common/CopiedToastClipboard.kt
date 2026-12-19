package com.az.notes.ui.common

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.NativeClipboard
import com.az.notes.R

/**
 * 包一层平台剪贴板：写入剪贴板成功后弹系统 Toast「已复制」。
 * 供 SelectionContainer 的选区复制等无自定义回调的复制路径提供反馈，
 * 通过 `CompositionLocalProvider(LocalClipboard provides ...)` 注入。
 */
@Composable
fun rememberCopiedToastClipboard(): Clipboard {
    val platform = LocalClipboard.current
    val context = LocalContext.current
    return remember(platform, context) {
        object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = platform.getClipEntry()

            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                platform.setClipEntry(clipEntry)
                if (clipEntry != null) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.msg_copied),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            override val nativeClipboard: NativeClipboard
                get() = platform.nativeClipboard
        }
    }
}
