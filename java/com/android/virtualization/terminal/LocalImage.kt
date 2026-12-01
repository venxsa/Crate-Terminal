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

import android.util.Log
import com.android.virtualization.terminal.MainActivity.Companion.TAG
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

internal object LocalImage {
    private val KERNEL_NAMES = listOf("Image", "Image.gz", "vmlinuz", "kernel")
    private val INITRD_NAMES = listOf("initrd.img", "initrd", "initramfs.img", "initrd.gz")
    private val DISK_NAMES = listOf("root_part", "rootfs.img", "rootfs", "disk.img", "debian.img", "root.img")
    private const val CMDLINE_FILE = "cmdline.txt"
    private const val DEFAULT_CMDLINE = "root=/dev/vda rw console=ttyAMA0"

    private fun dir(): File = ImageArchive.getSdcardPathForTesting().toFile()

    private fun find(names: List<String>): File? =
        names.map { File(dir(), it) }.firstOrNull { it.isFile }

    fun exists(): Boolean = find(KERNEL_NAMES) != null && find(DISK_NAMES) != null

    @Throws(IOException::class)
    fun installTo(dest: Path) {
        val kernel = find(KERNEL_NAMES) ?: throw IOException("kernel not found in ${dir()}")
        val disk = find(DISK_NAMES) ?: throw IOException("disk not found in ${dir()}")
        val initrd = find(INITRD_NAMES)

        Files.createDirectories(dest)
        Files.deleteIfExists(dest.resolve(InstalledImage.MARKER_FILENAME))

        Log.i(TAG, "installing local image from ${dir()}")
        Files.copy(kernel.toPath(), dest.resolve("kernel"), StandardCopyOption.REPLACE_EXISTING)
        if (initrd != null) {
            Files.copy(initrd.toPath(), dest.resolve("initrd"), StandardCopyOption.REPLACE_EXISTING)
        }
        Files.copy(disk.toPath(), dest.resolve("root_part"), StandardCopyOption.REPLACE_EXISTING)

        val cmdlineFile = File(dir(), CMDLINE_FILE)
        val cmdline =
            if (cmdlineFile.isFile) cmdlineFile.readText().trim().ifEmpty { DEFAULT_CMDLINE }
            else DEFAULT_CMDLINE

        val config =
            JSONObject()
                .put("name", "debian")
                .put("cpu_topology", "match_host")
                .put("memory_mib", 2048)
                .put("kernel", "\$PAYLOAD_DIR/kernel")
                .put("params", cmdline)
                .put("network", true)
                .put("display", JSONObject())
                .put(
                    "input",
                    JSONObject()
                        .put("touchscreen", true)
                        .put("keyboard", true)
                        .put("mouse", true)
                        .put("switches", false)
                        .put("trackpad", false),
                )
                .put(
                    "disks",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("writable", true)
                                .put("image", "\$PAYLOAD_DIR/root_part")
                        ),
                )
        if (initrd != null) {
            config.put("initrd", "\$PAYLOAD_DIR/initrd")
        }
        dest.resolve("vm_config.json").toFile().writeText(config.toString())
        dest.resolve("build_id").toFile().writeText("local ${InstalledImage.RELEASE_YEAR}\n")
        Files.createFile(dest.resolve(InstalledImage.MARKER_FILENAME))
    }
}
