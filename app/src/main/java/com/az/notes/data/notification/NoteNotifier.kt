package com.az.notes.data.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.az.notes.MainActivity
import com.az.notes.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 笔记通知发布器：把笔记标题与正文摘要发送到通知栏（无操作按钮，可滑动清除），
 * 点击通知经 [MainActivity] 打开对应笔记。同一笔记重复发送会替换原通知。
 */
@Singleton
class NoteNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val manager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_description)
            }
            manager.createNotificationChannel(channel)
        }
    }

    /**
     * 发布（或替换同笔记的）通知；无通知权限 / 应用或渠道通知被关闭时返回 false。
     */
    fun showNote(path: String, title: String, summary: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureChannel()
        val id = path.hashCode() and 0x7fffffff
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_NOTE
            putExtra(EXTRA_NOTE_PATH, path)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_note)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            // 点击通知不自动消失（保留在通知栏，可手动滑动清除）
            .setAutoCancel(false)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val ACTION_OPEN_NOTE = "com.az.notes.action.OPEN_NOTE"
        const val EXTRA_NOTE_PATH = "note_path"
        const val CHANNEL_ID = "note_notifications"
    }
}
