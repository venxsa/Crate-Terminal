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
import java.util.concurrent.CopyOnWriteArraySet

internal data class VmSpec(
    val kernel: String,
    val initrd: String?,
    val cmdline: String,
    val consoleKind: Int,
    val cpus: Int,
    val memoryMib: Int,
    val disks: List<VmDisk>,
    val network: Boolean,
    val forwards: List<String>,
    val gpu: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val input: Boolean,
) {
    val hasDisplay: Boolean
        get() = gpu > 0
}

internal data class VmDisk(val path: String, val readOnly: Boolean)

object CrateVm {
    const val STATE_RUNNING = 1
    const val STATE_STOPPED = 3
    const val STOP_ERROR = 4

    private const val BACKLOG_LIMIT = 512 * 1024
    private const val BACKLOG_KEEP = 256 * 1024

    interface OutputListener {
        fun onOutput(data: ByteArray)
    }

    interface FrameListener {
        fun onFrame(width: Int, height: Int)
    }

    private val lock = Any()
    private val outputListeners = CopyOnWriteArraySet<OutputListener>()
    private val frameListeners = CopyOnWriteArraySet<FrameListener>()
    private var backlog = ByteArray(BACKLOG_LIMIT + 65536)
    private var backlogLength = 0
    private var nativeLoaded = false

    val isLoaded: Boolean
        get() = nativeLoaded

    @Volatile var hasDisplay: Boolean = false
        private set

    @Volatile var hasInput: Boolean = false
        private set

    @Volatile var running: Boolean = false
        private set

    @Volatile var terminalColumns: Int = 0
        private set

    @Volatile var terminalRows: Int = 0
        private set

    @Volatile var onStopped: ((Int) -> Unit)? = null

    fun setTerminalSize(columns: Int, rows: Int) {
        terminalColumns = columns
        terminalRows = rows
    }

    fun attach(listener: OutputListener) {
        synchronized(lock) {
            outputListeners.remove(listener)
            if (backlogLength > 0) {
                listener.onOutput(withoutCursorQueries(backlog.copyOf(backlogLength)))
            }
            outputListeners.add(listener)
        }
    }

    private fun withoutCursorQueries(data: ByteArray): ByteArray =
        String(data, Charsets.ISO_8859_1)
            .replace("\u001b[6n", "")
            .toByteArray(Charsets.ISO_8859_1)

    fun detach(listener: OutputListener) {
        synchronized(lock) { outputListeners.remove(listener) }
    }

    fun addFrameListener(listener: FrameListener) {
        frameListeners.add(listener)
    }

    fun removeFrameListener(listener: FrameListener) {
        frameListeners.remove(listener)
    }

    fun write(bytes: ByteArray) {
        if (running) {
            CrateNative.consoleWrite(bytes, 0, bytes.size)
        }
    }

    internal fun dispatchOutput(data: ByteArray) {
        synchronized(lock) {
            if (backlogLength + data.size > backlog.size) {
                val keep = minOf(backlogLength, BACKLOG_KEEP)
                System.arraycopy(backlog, backlogLength - keep, backlog, 0, keep)
                backlogLength = keep
            }
            if (data.size <= backlog.size - backlogLength) {
                System.arraycopy(data, 0, backlog, backlogLength, data.size)
                backlogLength += data.size
            }
            outputListeners.forEach { it.onOutput(data) }
        }
    }

    internal fun dispatchState(state: Int, reason: Int) {
        Log.i(TAG, "crate state=$state reason=$reason")
        note("state=$state reason=$reason")
        if (state == STATE_STOPPED) {
            running = false
            onStopped?.invoke(reason)
        } else if (state == STATE_RUNNING) {
            running = true
        }
    }

    internal fun note(text: String) {
        dispatchOutput("\u001b[2m[crate] $text\u001b[0m\r\n".toByteArray())
    }

    internal fun dispatchFrame(width: Int, height: Int) {
        frameListeners.forEach { it.onFrame(width, height) }
    }

    @Synchronized
    internal fun launch(context: Context, spec: VmSpec): String? {
        if (!nativeLoaded) {
            try {
                System.loadLibrary("crate_jni")
            } catch (e: UnsatisfiedLinkError) {
                return "cannot load libcrate_jni.so: ${e.message}"
            }
            val libPath = File(context.applicationInfo.nativeLibraryDir, "libcrate.so")
            if (!libPath.exists()) {
                return "libcrate.so is missing from ${libPath.parent}"
            }
            val loadError = CrateNative.load(libPath.path)
            if (loadError != null) {
                return loadError
            }
            nativeLoaded = true
            Log.i(TAG, "crate api version ${CrateNative.apiVersion().toString(16)}")
        }

        synchronized(lock) {
            backlogLength = 0
        }
        note(
            "kernel=${File(spec.kernel).length()} initrd=${spec.initrd?.let { File(it).length() }} " +
                "disk=${spec.disks.joinToString { File(it.path).length().toString() }} " +
                "cpus=${spec.cpus} mem=${spec.memoryMib}"
        )
        note("cmdline: ${spec.cmdline}")
        hasDisplay = spec.hasDisplay
        hasInput = spec.input

        val createError =
            CrateNative.create(
                spec.kernel,
                spec.initrd,
                spec.cmdline,
                spec.cpus,
                spec.memoryMib,
                0,
                spec.disks.map { it.path }.toTypedArray(),
                spec.disks.map { if (it.readOnly) 1 else 0 }.toIntArray(),
                spec.network,
                spec.forwards.toTypedArray(),
                spec.consoleKind,
                spec.gpu,
                spec.displayWidth,
                spec.displayHeight,
                spec.input,
            )
        if (createError != null) {
            CrateNative.release()
            return createError
        }
        running = true
        val startError = CrateNative.start()
        note("start: ${startError ?: "ok"}")
        if (startError != null) {
            running = false
            CrateNative.release()
            return startError
        }
        return null
    }

    fun kill() {
        if (running) {
            CrateNative.kill()
        }
    }
}
