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

import android.app.ActivityManager
import android.content.Context
import com.google.gson.Gson
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import java.io.Reader
import java.lang.Exception
import java.lang.RuntimeException
import java.nio.file.Path

internal data class ConfigJson(
    private val cpu_topology: String?,
    private val memory_mib: Int = 1024,
    private val kernel: String?,
    private val initrd: String?,
    private val params: String?,
    private val network: Boolean,
    private val input: InputJson?,
    private val disks: Array<DiskJson>?,
    private val display: DisplayJson?,
    private val gpu: GpuJson?,
) {
    fun toSpec(
        context: Context,
        displayInfo: DisplayInfo?,
        backupDisk: String?,
        forwardedPorts: Set<Int>,
    ): VmSpec {
        val kernelPath = kernel?.takeIf { it.isNotEmpty() }
        if (kernelPath == null) {
            throw RuntimeException("vm_config.json has no kernel")
        }

        val vmDisks = mutableListOf<VmDisk>()
        disks?.forEach { d -> d.image?.let { vmDisks.add(VmDisk(it, !d.writable)) } }
        if (backupDisk != null) {
            vmDisks.add(VmDisk(backupDisk, false))
        }

        val (cmdline, consoleKind) = buildCmdline()

        val hasDisplay = display != null || gpu != null
        var width = 0
        var height = 0
        if (hasDisplay) {
            width = display?.width_pixels?.takeIf { it > 0 } ?: displayInfo?.width ?: 1280
            height = display?.height_pixels?.takeIf { it > 0 } ?: displayInfo?.height ?: 720
            val scale = minOf(1f, MAX_DISPLAY_SIDE / maxOf(width, height).toFloat())
            width = (width * scale).toInt().coerceIn(16, 4095)
            height = (height * scale).toInt().coerceIn(16, 4095)
        }

        return VmSpec(
            kernel = kernelPath,
            initrd = initrd?.takeIf { it.isNotEmpty() },
            cmdline = cmdline,
            consoleKind = consoleKind,
            cpus = chooseCpus(),
            memoryMib = chooseMemory(context),
            disks = vmDisks,
            network = network || forwardedPorts.isNotEmpty(),
            forwards = forwardedPorts.map { "tcp:127.0.0.1:$it:$it" },
            gpu = if (!hasDisplay) 0 else if (wantsVirgl()) 2 else 1,
            displayWidth = width,
            displayHeight = height,
            input = hasDisplay && (input == null || input.keyboard || input.mouse || input.touchscreen || input.trackpad),
        )
    }

    private fun wantsVirgl(): Boolean {
        return try {
            val file = File(ImageArchive.getSdcardPathForTesting().toFile(), "display.txt")
            file.isFile && file.readText().trim().lowercase() == "virgl"
        } catch (e: Exception) {
            false
        }
    }

    private fun chooseCpus(): Int {
        if (cpu_topology == "one_cpu") {
            return 1
        }
        return Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_CPUS)
    }

    private fun chooseMemory(context: Context): Int {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val hostMib = (info.totalMem / (1024 * 1024)).toInt()
        val limit = (hostMib / 2).coerceAtLeast(MIN_MEMORY_MIB)
        val wanted = memory_mib.coerceAtLeast(MIN_MEMORY_MIB)
        return (wanted.coerceAtMost(limit) / 2) * 2
    }

    private fun buildCmdline(): Pair<String, Int> {
        val tokens =
            (params ?: "")
                .split(" ")
                .filter { it.isNotEmpty() }
                .filterNot { it.startsWith("earlycon") }
                .map { if (it == "console=ttyS0") "console=ttyAMA0" else it }
                .toMutableList()
        val console = tokens.lastOrNull { it.startsWith("console=") }
        if (console == null) {
            tokens.add("console=ttyAMA0")
        }
        val kind = if ((console ?: "console=ttyAMA0").startsWith("console=hvc")) CONSOLE_VIRTIO else CONSOLE_SERIAL
        return Pair(tokens.joinToString(" "), kind)
    }

    internal data class InputJson(
        val touchscreen: Boolean,
        val keyboard: Boolean,
        val mouse: Boolean,
        val switches: Boolean,
        val trackpad: Boolean,
    )

    internal data class DiskJson(val writable: Boolean, val image: String?)

    internal data class DisplayJson(
        val scale: Float = 0f,
        val refresh_rate: Int = 0,
        val width_pixels: Int = 0,
        val height_pixels: Int = 0,
    )

    internal data class GpuJson(val backend: String?)

    companion object {
        const val CONSOLE_SERIAL = 0
        const val CONSOLE_VIRTIO = 1
        private const val MAX_CPUS = 8
        private const val MIN_MEMORY_MIB = 256
        private const val MAX_DISPLAY_SIDE = 1600f

        fun from(context: Context, jsonPath: Path): ConfigJson {
            try {
                FileReader(jsonPath.toFile()).use { fileReader ->
                    val content = replaceKeywords(fileReader, context)
                    return Gson().fromJson<ConfigJson?>(content, ConfigJson::class.java)
                }
            } catch (e: Exception) {
                throw RuntimeException("Failed to parse $jsonPath", e)
            }
        }

        @Throws(IOException::class)
        private fun replaceKeywords(r: Reader, context: Context): String {
            val rules: Map<String, String> =
                mapOf(
                    "\\\$PAYLOAD_DIR" to InstalledImage.getDefault(context).installDir.toString(),
                    "\\\$USER_ID" to currentUserId().toString(),
                    "\\\$PACKAGE_NAME" to context.getPackageName(),
                    "\\\$APP_DATA_DIR" to context.getDataDir().toString(),
                )

            return BufferedReader(r).useLines { lines ->
                lines
                    .map { line ->
                        rules.entries.fold(line) { acc, rule ->
                            acc.replace(rule.key.toRegex(), rule.value)
                        }
                    }
                    .joinToString("\n")
            }
        }
    }
}
