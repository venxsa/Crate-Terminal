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

import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.View
import android.view.inputmethod.InputMethodManager

class DisplayActivity : BaseActivity() {
    private lateinit var displayView: CrateDisplayView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_display)
        displayView = findViewById(R.id.display_view)
        findViewById<View>(R.id.keyboard_button).setOnClickListener { toggleKeyboard() }
        findViewById<View>(R.id.display_root).setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, 0, 0, insets.getInsets(WindowInsets.Type.ime()).bottom)
            insets
        }
        makeFullscreen()
    }

    private fun toggleKeyboard() {
        val inputMethod = getSystemService(InputMethodManager::class.java)
        displayView.requestFocus()
        if (displayView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) {
            inputMethod.hideSoftInputFromWindow(displayView.windowToken, 0)
        } else {
            inputMethod.showSoftInput(displayView, 0)
        }
    }

    override fun onResume() {
        super.onResume()
        displayView.requestFocus()
        CrateNative.displaySetActive(true)
    }

    override fun onPause() {
        super.onPause()
        CrateNative.displaySetActive(false)
    }

    private fun makeFullscreen() {
        val w = window
        w.setDecorFitsSystemWindows(false)
        val insetsCtrl = w.insetsController
        insetsCtrl?.hide(WindowInsets.Type.systemBars())
        insetsCtrl?.setSystemBarsBehavior(
            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        )
    }
}
