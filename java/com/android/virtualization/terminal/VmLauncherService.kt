/*
 * Copyright 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.virtualization.terminal

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.PowerManager
import android.os.ResultReceiver
import android.util.Log
import androidx.annotation.WorkerThread
import com.android.virtualization.terminal.MainActivity.Companion.PREFIX
import com.android.virtualization.terminal.MainActivity.Companion.TAG
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class VmLauncherService : Service() {
    private lateinit var bgThreads: ExecutorService
    private lateinit var mainWorkerThread: ExecutorService
    private lateinit var image: InstalledImage
    private val receivers = CopyOnWriteArrayList<ResultReceiver>()
    private var logListener: CrateVm.OutputListener? = null
    private var wakeLock: PowerManager.WakeLock? = null

    interface VmLauncherServiceCallback {
        fun onVmStart()

        fun onTerminalAvailable(info: TerminalInfo)

        fun onVmStop()

        fun onVmError()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()
        val threadFactory = TerminalThreadFactory(applicationContext)
        bgThreads = Executors.newCachedThreadPool(threadFactory)
        mainWorkerThread = Executors.newSingleThreadExecutor(threadFactory)
        image = InstalledImage.getDefault(this)
        wakeLock =
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:vm")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        val resultReceiver =
            intent.getParcelableExtra<ResultReceiver>(
                Intent.EXTRA_RESULT_RECEIVER,
                ResultReceiver::class.java,
            )!!

        when (intent.action) {
            ACTION_START_VM -> {
                val notification =
                    intent.getParcelableExtra<Notification>(
                        EXTRA_NOTIFICATION,
                        Notification::class.java,
                    )!!

                val displayInfo =
                    intent.getParcelableExtra(EXTRA_DISPLAY_INFO, DisplayInfo::class.java)

                val diskSize = intent.getLongExtra(EXTRA_DISK_SIZE, image.getApparentSize())

                mainWorkerThread.execute({
                    doStart(displayInfo, diskSize, resultReceiver)
                })

                startForeground(this.hashCode(), notification)
            }
            ACTION_SHUTDOWN_VM -> mainWorkerThread.execute({ doShutdown(resultReceiver) })
            else -> {
                Log.e(TAG, "Unknown command " + intent.action)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun resizeIfNecessary(image: InstalledImage, diskSize: Long) {
        try {
            val requested = InstalledImage.roundUp(diskSize)
            if (requested != image.getApparentSize()) {
                image.resize(requested)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Disk resize is skipped", e)
        }
    }

    @WorkerThread
    private fun doStart(
        displayInfo: DisplayInfo?,
        diskSize: Long,
        resultReceiver: ResultReceiver,
    ) {
        receivers.clear()
        receivers.add(resultReceiver)
        val image = InstalledImage.getDefault(this)

        if (CrateVm.running) {
            Log.w(TAG, "The VM is already running")
            resultReceiver.send(RESULT_START, null)
            resultReceiver.send(RESULT_TERMINAL_AVAIL, terminalBundle())
            return
        }

        val spec =
            try {
                resizeIfNecessary(image, diskSize)
                val backup = if (image.hasBackup()) image.backupFile.toString() else null
                ConfigJson.from(this, image.configPath)
                    .toSpec(
                        this,
                        displayInfo,
                        backup,
                        PortsStateManager.getInstance(this).getEnabledPorts(),
                    )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare the VM", e)
                failStart()
                return
            }

        CrateVm.onStopped = { reason ->
            val code = if (reason == CrateVm.STOP_ERROR) RESULT_ERROR else RESULT_STOP
            bgThreads.execute {
                CrateNative.release()
                stopSelf()
                receivers.forEach { it.send(code, null) }
            }
        }

        logListener =
            Logger.setup(getFileStreamPath("debian.log").toPath())?.also { CrateVm.attach(it) }

        val error = CrateVm.launch(this, spec)
        if (error != null) {
            Log.e(TAG, "Failed to start the VM: $error")
            failStart()
            return
        }

        receivers.forEach {
            it.send(RESULT_START, null)
            it.send(RESULT_TERMINAL_AVAIL, terminalBundle())
        }
    }

    private fun terminalBundle(): Bundle {
        val bundle = Bundle()
        bundle.putString(KEY_TERMINAL_IPADDRESS, "console")
        bundle.putInt(KEY_TERMINAL_PORT, 0)
        return bundle
    }

    private fun failStart() {
        receivers.forEach { it.send(RESULT_ERROR, null) }
        stopSelf()
    }

    private fun createNotificationForTerminalClose(): Notification {
        val stopIntent = Intent()
        stopIntent.setClass(this, VmLauncherService::class.java)
        stopIntent.setAction(ACTION_SHUTDOWN_VM)
        val stopPendingIntent =
            PendingIntent.getService(
                this,
                0,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val icon = Icon.createWithResource(this, R.drawable.ic_launcher_foreground)
        val stopActionText: String? =
            resources.getString(R.string.service_notification_force_quit_action)
        val stopNotificationTitle: String? =
            resources.getString(R.string.service_notification_close_title)
        return Notification.Builder(this, Application.CHANNEL_SYSTEM_EVENTS_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(stopNotificationTitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(icon, stopActionText, stopPendingIntent).build())
            .build()
    }

    @WorkerThread
    private fun doShutdown(resultReceiver: ResultReceiver?) {
        if (resultReceiver != null) {
            receivers.add(resultReceiver)
        }
        if (CrateVm.running) {
            getSystemService(NotificationManager::class.java)
                .notify(this.hashCode(), createNotificationForTerminalClose())
            CrateVm.kill()
        } else {
            resultReceiver?.send(RESULT_STOP, null)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (CrateVm.isLoaded) {
            CrateVm.kill()
            CrateNative.waitStopped(SHUTDOWN_TIMEOUT_MS)
            CrateNative.release()
        }
        CrateVm.onStopped = null
        wakeLock?.let { if (it.isHeld) it.release() }
        logListener?.let { CrateVm.detach(it) }
        getSystemService(NotificationManager::class.java).cancelAll()
        bgThreads.shutdownNow()
        mainWorkerThread.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START_VM: String = PREFIX + "ACTION_START_VM"
        private const val EXTRA_NOTIFICATION = PREFIX + "EXTRA_NOTIFICATION"
        private const val EXTRA_DISPLAY_INFO = PREFIX + "EXTRA_DISPLAY_INFO"
        private const val EXTRA_DISK_SIZE = PREFIX + "EXTRA_DISK_SIZE"

        private const val ACTION_SHUTDOWN_VM: String = PREFIX + "ACTION_SHUTDOWN_VM"

        private const val RESULT_START = 0
        private const val RESULT_STOP = 1
        private const val RESULT_ERROR = 2
        private const val RESULT_TERMINAL_AVAIL = 3

        private const val KEY_TERMINAL_IPADDRESS = "address"
        private const val KEY_TERMINAL_PORT = "port"

        private const val SHUTDOWN_TIMEOUT_MS = 3000L

        private fun prepareIntent(context: Context, callback: VmLauncherServiceCallback): Intent {
            val intent = Intent(context.getApplicationContext(), VmLauncherService::class.java)
            val resultReceiver =
                object : ResultReceiver(Handler(Looper.myLooper()!!)) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        when (resultCode) {
                            RESULT_START -> callback.onVmStart()
                            RESULT_TERMINAL_AVAIL -> {
                                val ipAddress = resultData!!.getString(KEY_TERMINAL_IPADDRESS)
                                val port = resultData.getInt(KEY_TERMINAL_PORT)
                                callback.onTerminalAvailable(TerminalInfo(ipAddress!!, port))
                            }
                            RESULT_STOP -> callback.onVmStop()
                            RESULT_ERROR -> callback.onVmError()
                            else -> Log.e(TAG, "unknown result code: " + resultCode)
                        }
                    }
                }

            val parcel = Parcel.obtain()
            resultReceiver.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            intent.putExtra(
                Intent.EXTRA_RESULT_RECEIVER,
                ResultReceiver.CREATOR.createFromParcel(parcel).also { parcel.recycle() },
            )
            return intent
        }

        fun getIntentForStart(
            context: Context,
            callback: VmLauncherServiceCallback,
            notification: Notification?,
            displayInfo: DisplayInfo,
            diskSize: Long?,
        ): Intent {
            val i = prepareIntent(context, callback)
            i.setAction(ACTION_START_VM)
            i.putExtra(EXTRA_NOTIFICATION, notification)
            i.putExtra(EXTRA_DISPLAY_INFO, displayInfo)
            if (diskSize != null) {
                i.putExtra(EXTRA_DISK_SIZE, diskSize)
            }
            return i
        }

        fun getIntentForShutdown(context: Context, callback: VmLauncherServiceCallback): Intent {
            val i = prepareIntent(context, callback)
            i.setAction(ACTION_SHUTDOWN_VM)
            return i
        }
    }
}

data class TerminalInfo(val ipAddress: String, val port: Int)

data class DisplayInfo(val width: Int, val height: Int, val dpi: Int, val refreshRate: Int) :
    Parcelable {
    constructor(
        source: Parcel
    ) : this(source.readInt(), source.readInt(), source.readInt(), source.readInt())

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(width)
        dest.writeInt(height)
        dest.writeInt(dpi)
        dest.writeInt(refreshRate)
    }

    companion object {
        @JvmField
        val CREATOR =
            object : Parcelable.Creator<DisplayInfo> {
                override fun createFromParcel(source: Parcel): DisplayInfo = DisplayInfo(source)

                override fun newArray(size: Int) = arrayOfNulls<DisplayInfo>(size)
            }
    }
}
