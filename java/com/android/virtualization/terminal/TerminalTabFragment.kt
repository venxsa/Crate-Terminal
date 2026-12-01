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

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import java.io.ByteArrayOutputStream

class TerminalTabFragment() : Fragment() {
    private lateinit var terminalView: TerminalView
    private lateinit var bootProgressView: View
    private lateinit var id: String
    private val terminalViewModel: TerminalViewModel by activityViewModels()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val pendingLock = Any()
    private val pending = ByteArrayOutputStream()
    private var flushScheduled = false

    private val outputListener =
        object : CrateVm.OutputListener {
            override fun onOutput(data: ByteArray) {
                synchronized(pendingLock) {
                    pending.write(data, 0, data.size)
                    if (!flushScheduled) {
                        flushScheduled = true
                        uiHandler.postDelayed(flushRunnable, FLUSH_DELAY_MS)
                    }
                }
            }
        }

    private val flushRunnable = Runnable {
        val bytes: ByteArray
        synchronized(pendingLock) {
            bytes = pending.toByteArray()
            pending.reset()
            flushScheduled = false
        }
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(CHUNK_BYTES, bytes.size - offset)
            val encoded = Base64.encodeToString(bytes, offset, length, Base64.NO_WRAP)
            terminalView.evaluateJavascript("term.writeB64('$encoded')", null)
            offset += length
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_terminal_tab, container, false)
        arguments?.let { id = it.getString("id")!! }
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        terminalView = view.findViewById(R.id.webview)
        bootProgressView = view.findViewById(R.id.boot_progress)
        initializeWebView()
        terminalView.webViewClient = TerminalWebViewClient()
        (activity as MainActivity).connectToTerminalService(terminalView)
    }

    override fun onResume() {
        super.onResume()
        updateFocus()
    }

    private fun initializeWebView() {
        terminalView.settings.javaScriptEnabled = true
        terminalView.settings.domStorageEnabled = true
        terminalView.settings.allowFileAccess = true
        terminalView.settings.cacheMode = WebSettings.LOAD_DEFAULT

        terminalView.webChromeClient = TerminalWebChromeClient()
        terminalView.addJavascriptInterface(TerminalViewInterface(), "TerminalApp")

        (activity as MainActivity).modifierKeysController.addTerminalView(terminalView)
        terminalViewModel.terminalViews.add(terminalView)
    }

    private inner class TerminalWebChromeClient : WebChromeClient()

    inner class TerminalViewInterface {
        @JavascriptInterface
        fun closeTab() {
            if (terminalViewModel.terminalTabs.containsKey(id)) {
                activity?.runOnUiThread {
                    val mainActivity = (activity as MainActivity)
                    mainActivity.closeTab(terminalViewModel.terminalTabs[id]!!)
                }
            }
        }

        @JavascriptInterface
        fun input(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            CrateVm.write(bytes)
        }

        @JavascriptInterface
        fun resize(columns: Int, rows: Int) {
            CrateVm.setTerminalSize(columns, rows)
        }

        @JavascriptInterface
        fun setTitle(title: String) {
            activity?.runOnUiThread {
                terminalViewModel.terminalTabs[id]
                    ?.customView
                    ?.findViewById<TextView>(R.id.tab_title)
                    ?.text = title
            }
        }

        @JavascriptInterface
        fun ready() {
            CrateVm.attach(outputListener)
            activity?.runOnUiThread {
                bootProgressView.visibility = View.GONE
                terminalView.visibility = View.VISIBLE
                updateMainActivity()
                updateFocus()
            }
        }
    }

    private inner class TerminalWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            val intent = Intent(Intent.ACTION_VIEW, request?.url)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            return true
        }
    }

    private fun updateMainActivity() {
        val mainActivity = activity as MainActivity? ?: return
        if (CrateVm.hasDisplay) {
            mainActivity.displayMenu?.visibility = View.VISIBLE
            mainActivity.displayMenu?.isEnabled = true
        }
        mainActivity.bootCompleted.open()
    }

    private fun updateFocus() {
        if (terminalViewModel.selectedTabViewId == id) {
            terminalView.requestFocus()
        }
    }

    companion object {
        const val TAG: String = "VmTerminalApp"
        private const val FLUSH_DELAY_MS = 16L
        private const val CHUNK_BYTES = 48 * 1024
    }

    override fun onDestroy() {
        CrateVm.detach(outputListener)
        uiHandler.removeCallbacks(flushRunnable)
        terminalViewModel.terminalViews.remove(terminalView)
        super.onDestroy()
    }
}
