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

import android.content.Context
import android.util.Log
import com.android.virtualization.terminal.MainActivity.Companion.TAG
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject

internal object LocalImage {
    private val KERNEL_NAMES = listOf("Image", "Image.gz", "vmlinuz", "kernel")
    private val INITRD_NAMES = listOf("initrd.img", "initrd", "initramfs.img", "initrd.gz")
    private val DISK_NAMES = listOf("root_part", "rootfs.img", "rootfs", "disk.img", "debian.img", "root.img")
    private const val CMDLINE_FILE = "cmdline.txt"
    private const val DEFAULT_CMDLINE = "root=/dev/vda rw console=ttyAMA0"
    private const val ASSET_DIR = "debian"
    private const val ASSET_DISK = "root_part.gz"

    private fun dir(): File = ImageArchive.getSdcardPathForTesting().toFile()

    private fun find(names: List<String>): File? =
        names.map { File(dir(), it) }.firstOrNull { it.isFile }

    private fun hasFiles(): Boolean = find(KERNEL_NAMES) != null && find(DISK_NAMES) != null

    private fun hasBundled(context: Context): Boolean =
        context.assets.list(ASSET_DIR)?.contains(ASSET_DISK) == true

    fun exists(context: Context): Boolean = hasFiles() || hasBundled(context)

    @Throws(IOException::class)
    fun installTo(context: Context, dest: Path) {
        if (hasFiles()) {
            installFromFiles(dest)
        } else {
            installFromAssets(context, dest)
        }
    }

    private fun prepare(dest: Path) {
        Files.createDirectories(dest)
        Files.deleteIfExists(dest.resolve(InstalledImage.MARKER_FILENAME))
    }

    private fun readCmdline(): String {
        val cmdlineFile = File(dir(), CMDLINE_FILE)
        return if (cmdlineFile.isFile) cmdlineFile.readText().trim().ifEmpty { DEFAULT_CMDLINE }
        else DEFAULT_CMDLINE
    }

    @Throws(IOException::class)
    private fun installFromFiles(dest: Path) {
        val kernel = find(KERNEL_NAMES) ?: throw IOException("kernel not found in ${dir()}")
        val disk = find(DISK_NAMES) ?: throw IOException("disk not found in ${dir()}")
        val initrd = find(INITRD_NAMES)

        prepare(dest)
        Log.i(TAG, "installing local image from ${dir()}")
        Files.copy(kernel.toPath(), dest.resolve("kernel"), StandardCopyOption.REPLACE_EXISTING)
        if (initrd != null) {
            Files.copy(initrd.toPath(), dest.resolve("initrd"), StandardCopyOption.REPLACE_EXISTING)
        }
        Files.copy(disk.toPath(), dest.resolve("root_part"), StandardCopyOption.REPLACE_EXISTING)
        finish(dest, initrd != null, readCmdline())
    }

    @Throws(IOException::class)
    private fun installFromAssets(context: Context, dest: Path) {
        prepare(dest)
        Log.i(TAG, "installing the bundled system")
        val names = context.assets.list(ASSET_DIR) ?: emptyArray()
        val kernel =
            KERNEL_NAMES.firstOrNull { it in names }
                ?: throw IOException("kernel not found in assets: ${names.joinToString()}")
        context.assets.open("$ASSET_DIR/$kernel").use { input ->
            Files.copy(input, dest.resolve("kernel"), StandardCopyOption.REPLACE_EXISTING)
        }
        val initrd = INITRD_NAMES.firstOrNull { it in names }
        if (initrd != null) {
            context.assets.open("$ASSET_DIR/$initrd").use { input ->
                Files.copy(input, dest.resolve("initrd"), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        GZIPInputStream(context.assets.open("$ASSET_DIR/$ASSET_DISK"), 1 shl 16).use { input ->
            copySparse(input, dest.resolve("root_part"))
        }
        val cmdline =
            if (CMDLINE_FILE in names) {
                context.assets.open("$ASSET_DIR/$CMDLINE_FILE").use {
                    it.readBytes().decodeToString().trim()
                }
            } else {
                DEFAULT_CMDLINE
            }
        finish(dest, initrd != null, cmdline)
    }

    @Throws(IOException::class)
    private fun copySparse(input: InputStream, dest: Path) {
        Files.deleteIfExists(dest)
        val buffer = ByteArray(1 shl 16)
        RandomAccessFile(dest.toFile(), "rw").use { output ->
            var position = 0L
            while (true) {
                var length = 0
                while (length < buffer.size) {
                    val read = input.read(buffer, length, buffer.size - length)
                    if (read < 0) break
                    length += read
                }
                if (length == 0) break
                if (!isZero(buffer, length)) {
                    output.seek(position)
                    output.write(buffer, 0, length)
                }
                position += length
            }
            output.setLength(position)
        }
    }

    private fun isZero(buffer: ByteArray, length: Int): Boolean {
        for (i in 0 until length) {
            if (buffer[i] != 0.toByte()) return false
        }
        return true
    }

    @Throws(IOException::class)
    private fun finish(dest: Path, hasInitrd: Boolean, cmdline: String) {
        val config =
            JSONObject()
                .put("name", "debian")
                .put("cpu_topology", "match_host")
                .put("memory_mib", 1024)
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
        if (hasInitrd) {
            config.put("initrd", "\$PAYLOAD_DIR/initrd")
        }
        dest.resolve("vm_config.json").toFile().writeText(config.toString())
        dest.resolve("build_id").toFile().writeText("local ${InstalledImage.RELEASE_YEAR}\n")
        Files.createFile(dest.resolve(InstalledImage.MARKER_FILENAME))
    }
}
