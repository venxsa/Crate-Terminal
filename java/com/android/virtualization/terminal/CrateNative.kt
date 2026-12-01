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

import android.graphics.Bitmap

object CrateNative {
    @JvmStatic external fun load(path: String): String?

    @JvmStatic external fun apiVersion(): Int

    @JvmStatic
    external fun create(
        kernel: String,
        initrd: String?,
        cmdline: String,
        cpus: Int,
        memoryMib: Int,
        jitMib: Int,
        disks: Array<String>,
        diskFlags: IntArray,
        net: Boolean,
        forwards: Array<String>,
        consoleKind: Int,
        gpu: Int,
        displayWidth: Int,
        displayHeight: Int,
        input: Boolean,
    ): String?

    @JvmStatic external fun start(): String?

    @JvmStatic external fun kill()

    @JvmStatic external fun waitStopped(timeoutMs: Long): Boolean

    @JvmStatic external fun state(): Int

    @JvmStatic external fun release()

    @JvmStatic external fun consoleWrite(data: ByteArray, offset: Int, length: Int)

    @JvmStatic external fun displaySetActive(active: Boolean)

    @JvmStatic external fun displaySetMode(width: Int, height: Int)

    @JvmStatic external fun blit(bitmap: Bitmap): Boolean

    @JvmStatic external fun inputKey(code: Int, down: Boolean)

    @JvmStatic external fun inputPointer(x: Int, y: Int, buttons: Int)

    @JvmStatic external fun inputScroll(dx: Int, dy: Int)

    @JvmStatic
    fun onConsoleOutput(data: ByteArray) {
        CrateVm.dispatchOutput(data)
    }

    @JvmStatic
    fun onState(state: Int, reason: Int) {
        CrateVm.dispatchState(state, reason)
    }

    @JvmStatic
    fun onFrame(width: Int, height: Int) {
        CrateVm.dispatchFrame(width, height)
    }
}
