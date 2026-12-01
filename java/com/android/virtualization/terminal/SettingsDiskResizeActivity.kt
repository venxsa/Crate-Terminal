/*
 * Copyright (C) 2024 The Android Open Source Project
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

import android.content.Context
import android.content.Intent
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Bundle
import android.os.storage.StorageManager
import android.os.storage.StorageManager.UUID_DEFAULT
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.util.Log
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.android.virtualization.terminal.VmLauncherService.VmLauncherServiceCallback
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.io.IOException
import java.util.Locale
import java.util.regex.Pattern
import kotlin.concurrent.thread

class SettingsDiskResizeActivity : AppCompatActivity() {
    private val numberPattern: Pattern = Pattern.compile("[\\d]*[\\٫.,]?[\\d]+")
    private val defaultHostReserveSizeMb: Long = 5 shl 10

    private var diskSizeStepMb: Long = 0
    private var diskSizeMb: Long = 0
    private lateinit var buttons: View
    private lateinit var cancelButton: View
    private lateinit var resizeButton: View
    private lateinit var diskSizeText: TextView
    private lateinit var diskMaxSizeText: TextView
    private lateinit var diskSizeSlider: SeekBar

    private fun bytesToMb(bytes: Long): Long {
        return bytes shr 20
    }

    private fun mbToBytes(bytes: Long): Long {
        return bytes shl 20
    }

    private fun getAvailableSizeMb(): Long {
        var storageManager =
            applicationContext.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val hostAllocatableMb = bytesToMb(storageManager.getAllocatableBytes(UUID_DEFAULT))
        return diskSizeMb + hostAllocatableMb
    }

    private fun mbToProgress(bytes: Long): Int {
        return (bytes / diskSizeStepMb).toInt()
    }

    private fun progressToMb(progress: Int): Long {
        return progress * diskSizeStepMb
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_disk_resize)

        diskSizeStepMb = 1024

        val image = InstalledImage.getDefault(this)
        diskSizeMb = bytesToMb(image.getApparentSize())
        diskSizeText = findViewById<TextView>(R.id.settings_disk_resize_resize_gb_assigned)!!
        diskMaxSizeText = findViewById<TextView>(R.id.settings_disk_resize_resize_gb_max)

        buttons = findViewById<View>(R.id.buttons)
        diskSizeSlider = findViewById<SeekBar>(R.id.settings_disk_resize_disk_size_slider)!!
        cancelButton = findViewById<View>(R.id.settings_disk_resize_cancel_button)
        resizeButton = findViewById<View>(R.id.settings_disk_resize_resize_button)
        diskSizeSlider.max = currentProgress()
        diskSizeSlider.min = currentProgress()
        diskSizeSlider.progress = currentProgress()
        diskSizeSlider.isEnabled = false
        updateSliderText(diskSizeMb)
        loadMaxSize()

        diskSizeSlider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    val changed = progress > currentProgress()
                    updateSliderText(if (changed) progressToMb(progress) else diskSizeMb)
                    buttons.isVisible = changed
                    cancelButton.isVisible = changed
                    resizeButton.isVisible = changed
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    // no-op
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    // no-op
                }
            }
        )

        cancelButton.setOnClickListener { cancel() }

        resizeButton.setOnClickListener { showConfirmationDialog() }
    }

    private fun currentProgress(): Int {
        return mbToProgress(diskSizeMb + diskSizeStepMb - 1)
    }

    private fun loadMaxSize() {
        thread {
            var maxDiskSizeMb =
                try {
                    getAvailableSizeMb()
                } catch (e: Exception) {
                    Log.e(MainActivity.TAG, "Cannot read free space", e)
                    diskSizeMb + (16L shl 10)
                }
            if (maxDiskSizeMb - defaultHostReserveSizeMb > diskSizeMb) {
                maxDiskSizeMb -= defaultHostReserveSizeMb
            }
            runOnUiThread {
                diskSizeSlider.max = maxOf(mbToProgress(maxDiskSizeMb), currentProgress())
                diskSizeSlider.isEnabled = true
                updateMaxSizeText(progressToMb(diskSizeSlider.max))
            }
        }
    }

    fun cancel() {
        diskSizeSlider.progress = currentProgress()
        buttons.isVisible = false
    }

    fun showConfirmationDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_disk_resize_title)
            .setMessage(R.string.settings_disk_resize_resize_confirm_dialog_message)
            .setPositiveButton(R.string.settings_disk_resize_resize_confirm_dialog_confirm) { _, _
                ->
                resize()
            }
            .setNegativeButton(R.string.settings_disk_resize_resize_cancel) { _, _ -> cancel() }
            .create()
            .show()
    }

    private fun resize() {
        val desiredDiskSizeMb = progressToMb(diskSizeSlider.progress)
        val availableSizeMb =
            try {
                getAvailableSizeMb()
            } catch (e: Exception) {
                desiredDiskSizeMb
            }
        if (availableSizeMb < desiredDiskSizeMb) {
            Snackbar.make(
                    findViewById(android.R.id.content),
                    R.string.settings_disk_resize_not_enough_space_message,
                    Snackbar.LENGTH_SHORT,
                )
                .show()
            diskSizeSlider.max = mbToProgress(availableSizeMb)
            updateMaxSizeText(availableSizeMb)
            cancel()
            return
        }

        buttons.isVisible = false
        diskSizeSlider.isEnabled = false

        val appContext = applicationContext
        thread {
            val resized =
                try {
                    InstalledImage.getDefault(appContext).resize(mbToBytes(desiredDiskSizeMb))
                } catch (e: IOException) {
                    Log.e(MainActivity.TAG, "Failed to resize the disk", e)
                    null
                }
            runOnUiThread {
                if (resized == null) {
                    diskSizeSlider.isEnabled = true
                    cancel()
                    Snackbar.make(
                            findViewById(android.R.id.content),
                            R.string.settings_disk_resize_failed_message,
                            Snackbar.LENGTH_LONG,
                        )
                        .show()
                } else {
                    diskSizeMb = bytesToMb(resized)
                    restartVm()
                }
            }
        }
    }

    private fun restartVm() {
        val appContext = applicationContext
        val intent =
            VmLauncherService.getIntentForShutdown(
                this,
                object : VmLauncherServiceCallback {
                    override fun onVmStart() {}

                    override fun onTerminalAvailable(info: TerminalInfo) {}

                    override fun onVmStop() {
                        val launch =
                            appContext.packageManager.getLaunchIntentForPackage(
                                appContext.packageName
                            )!!
                        launch.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        )
                        startActivity(launch)
                        finish()
                    }

                    override fun onVmError() {}
                },
            )
        startService(intent)
    }

    fun updateSliderText(sizeMb: Long) {
        diskSizeText.text =
            enlargeFontOfNumber(
                getString(
                    R.string.settings_disk_resize_resize_gb_assigned_format,
                    localizedFileSize(sizeMb, /* isShort= */ true),
                )
            )
        diskSizeSlider.stateDescription =
            getString(
                R.string.settings_disk_resize_resize_gb_assigned_format,
                localizedFileSize(sizeMb, /* isShort= */ false),
            )
    }

    fun updateMaxSizeText(sizeMb: Long) {
        diskMaxSizeText.text =
            getString(
                R.string.settings_disk_resize_resize_gb_max_format,
                localizedFileSize(sizeMb, /* isShort= */ true),
            )
    }

    fun localizedFileSize(sizeMb: Long, isShort: Boolean): String {
        val sizeGb = sizeMb / (1 shl 10).toFloat()
        val measure = Measure(sizeGb, MeasureUnit.GIGABYTE)

        val localeFromContext: Locale = resources.configuration.locales[0]
        val numberFormatter: NumberFormat = NumberFormat.getInstance(localeFromContext)
        numberFormatter.minimumFractionDigits = 1
        numberFormatter.maximumFractionDigits = 1

        val formatWidth =
            if (isShort) MeasureFormat.FormatWidth.SHORT else MeasureFormat.FormatWidth.WIDE
        val measureFormat: MeasureFormat =
            MeasureFormat.getInstance(localeFromContext, formatWidth, numberFormatter)
        return measureFormat.format(measure)
    }

    fun enlargeFontOfNumber(summary: CharSequence): CharSequence {
        if (TextUtils.isEmpty(summary)) {
            return ""
        }

        val matcher = numberPattern.matcher(summary)
        if (matcher.find()) {
            val spannableSummary = SpannableString(summary)
            spannableSummary.setSpan(
                RelativeSizeSpan(2f),
                matcher.start(),
                matcher.end(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            return spannableSummary
        }
        return summary
    }
}
