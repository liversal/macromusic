package com.liversal.macromusic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AudioExtractionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private var activeTaskCount = 0
    private var latestStartId = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()

        val action = intent?.action
        val title = intent?.getStringExtra(MacroMusicContract.EXTRA_TITLE)?.trim()
        val serviceName = intent?.getStringExtra(MacroMusicContract.EXTRA_SERVICE)
        val playerPackage = intent?.getStringExtra(MacroMusicContract.EXTRA_PLAYER)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val notification = buildNotification(title)
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)

        synchronized(stateLock) {
            activeTaskCount += 1
            latestStartId = startId
        }

        serviceScope.launch {
            try {
                if (MacroMusicContract.isExtractAction(action)) {
                    handleExtraction(
                        title = title,
                        rawService = serviceName,
                        playerPackage = playerPackage
                    )
                }
            } finally {
                completeTask()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun handleExtraction(
        title: String?,
        rawService: String?,
        playerPackage: String?
    ) {
        if (title.isNullOrEmpty()) {
            MacroMusicContract.sendExtractionResult(
                context = this,
                result = MacroMusicContract.RESULT_FAIL,
                link = "",
                error = MacroMusicContract.ERROR_MISSING_TITLE
            )
            return
        }

        val extractionResult = NewPipeAudioExtractor.extractAudioUrl(
            title = title,
            rawService = rawService,
            onProgress = { message -> updateProgressNotification(title, message) }
        )

        extractionResult.fold(
            onSuccess = { audioUrl ->
                val openedInPlayer = playerPackage != null &&
                    isPlayerInstalledAndOpen(audioUrl, playerPackage)
                if (!openedInPlayer) {
                    MacroMusicContract.sendExtractionResult(
                        context = this,
                        result = MacroMusicContract.RESULT_SUCCESS,
                        link = audioUrl,
                        error = ""
                    )
                }
            },
            onFailure = { error ->
                MacroMusicContract.sendExtractionResult(
                    context = this,
                    result = MacroMusicContract.RESULT_FAIL,
                    link = "",
                    error = extractErrorMessage(error)
                )
            }
        )
    }

    private fun isPlayerInstalledAndOpen(link: String, playerPackage: String): Boolean {
        val playIntent = if (playerPackage == VLC_PACKAGE) {
            Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse(link)
                component = ComponentName(VLC_PACKAGE, VLC_VIDEO_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(link), "audio/*")
                setPackage(playerPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        if (!isPlayerInstalled(playerPackage, playIntent)) return false

        return try {
            startActivity(playIntent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun isPlayerInstalled(packageName: String, intent: Intent): Boolean {
        return try {
            if (packageName == VLC_PACKAGE) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageInfo(
                        packageName,
                        PackageManager.PackageInfoFlags.of(0)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageInfo(packageName, 0)
                }
                true
            } else {
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.queryIntentActivities(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
                resolved.any { it.activityInfo.packageName == packageName }
            }
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun updateProgressNotification(title: String?, message: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle(title?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name))
            .setContentText(message)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
    }

    private fun completeTask() {
        synchronized(stateLock) {
            activeTaskCount = (activeTaskCount - 1).coerceAtLeast(0)
            if (activeTaskCount == 0) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId)
            }
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String?): Notification {
        val contentText = if (!title.isNullOrEmpty()) {
            getString(R.string.notification_text_extracting, title)
        } else {
            getString(R.string.notification_text_extracting_default)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle(getString(R.string.notification_title_extracting))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun extractErrorMessage(error: Throwable): String {
        return error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error.toString()
    }

    companion object {
        private const val CHANNEL_ID = "macromusic_extraction"
        private const val NOTIFICATION_ID = 1001
        private const val VLC_PACKAGE = "org.videolan.vlc"
        private const val VLC_VIDEO_ACTIVITY =
            "org.videolan.vlc.gui.video.VideoPlayerActivity"
    }
}
