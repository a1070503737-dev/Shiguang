package com.personal.photorestore

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class BatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repo
        get() = (application as RestoreApp).repository

    private val manager
        get() = getSystemService(NotificationManager::class.java)

    private var worker: kotlinx.coroutines.Job? = null

    companion object {
        val running = MutableStateFlow(false)

        fun launch(c: Context, type: String, target: Long = 0) {
            if (!running.compareAndSet(false, true)) return
            try {
                c.startForegroundService(
                    Intent(c, BatchService::class.java).setAction(type).putExtra("target", target)
                )
            } catch (t: Exception) {
                running.value = false
                throw t
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(
            NotificationChannel("batch", "本地媒体处理", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(job: Job): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                7,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(this, "batch")
            .setSmallIcon(R.drawable.mono)
            .setContentTitle(
                "拾光 · " + job.type + "  " + job.done + if (job.total > 0) " / " + job.total else ""
            )
            .setContentText(job.current)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .setProgress(job.total, job.done, job.total == 0)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker?.isActive == true) return START_NOT_STICKY
        val type = intent?.action ?: return START_NOT_STICKY
        val serviceType =
            if (Build.VERSION.SDK_INT >= 35 && type !in listOf("扫描", "导出报告"))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(13, notification(Job(type = type)), serviceType)
        } catch (e: Exception) {
            scope.launch {
                repo.db.save(Job(type = type, status = "启动失败", current = reason(e)))
                running.value = false
                stopSelf()
            }
            return START_NOT_STICKY
        }
        repo.command = ""
        worker =
            scope.launch {
                val lock =
                    getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "拾光:batch")
                try {
                    lock.acquire(6 * 3600000L)
                    repo.run(type, intent.getLongExtra("target", 0), options.first()) {
                        manager.notify(13, notification(it))
                    }
                } finally {
                    if (lock.isHeld) lock.release()
                    withContext(NonCancellable + Dispatchers.Main) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        running.value = false
                        stopSelf()
                    }
                }
            }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        repo.command = "系统运行时限"
        worker?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        running.value = false
        super.onDestroy()
    }
}
