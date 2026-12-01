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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.InputType
import android.util.AttributeSet
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlin.math.roundToInt

class CrateDisplayView(context: Context, attrs: AttributeSet?) :
    View(context, attrs), CrateVm.FrameListener {
    private var bitmap: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val target = RectF()
    private var buttons = 0
    private var twoFingers = false
    private var twoFingersScrolled = false
    private var twoFingerStartY = 0f
    private val scrollStep = 32f * resources.displayMetrics.density
    private var frameWidth = 0
    private var frameHeight = 0

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        CrateVm.addFrameListener(this)
        CrateNative.displaySetActive(true)
    }

    override fun onDetachedFromWindow() {
        CrateNative.displaySetActive(false)
        CrateVm.removeFrameListener(this)
        super.onDetachedFromWindow()
    }

    override fun onFrame(width: Int, height: Int) {
        frameWidth = width
        frameHeight = height
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF000000.toInt())
        val width = frameWidth
        val height = frameHeight
        if (width <= 0 || height <= 0) {
            return
        }
        var bmp = bitmap
        if (bmp == null || bmp.width != width || bmp.height != height) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = bmp
        }
        CrateNative.blit(bmp)
        computeTarget(width, height)
        canvas.drawBitmap(bmp, null, target, paint)
    }

    private fun computeTarget(width: Int, height: Int) {
        val scale = minOf(this.width.toFloat() / width, this.height.toFloat() / height)
        val w = width * scale
        val h = height * scale
        val left = (this.width - w) / 2f
        val top = (this.height - h) / 2f
        target.set(left, top, left + w, top + h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidate()
    }

    private fun pointerX(event: MotionEvent): Int {
        val w = target.width()
        if (w <= 0f) return 0
        return (((event.x - target.left) / w).coerceIn(0f, 1f) * 32767f).roundToInt()
    }

    private fun pointerY(event: MotionEvent): Int {
        val h = target.height()
        if (h <= 0f) return 0
        return (((event.y - target.top) / h).coerceIn(0f, 1f) * 32767f).roundToInt()
    }

    private fun mouseButtons(state: Int): Int {
        var b = 0
        if (state and MotionEvent.BUTTON_PRIMARY != 0) b = b or 1
        if (state and MotionEvent.BUTTON_SECONDARY != 0) b = b or 2
        if (state and MotionEvent.BUTTON_TERTIARY != 0) b = b or 4
        return b
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!CrateVm.hasInput) {
            return false
        }
        requestFocus()
        val isMouse = event.source and InputDevice.SOURCE_MOUSE != 0
        if (!isMouse && handleTwoFingers(event)) {
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_MOVE -> {
                buttons = if (isMouse) mouseButtons(event.buttonState) else 1
                CrateNative.inputPointer(pointerX(event), pointerY(event), buttons)
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                CrateNative.inputPointer(pointerX(event), pointerY(event), 0)
                buttons = 0
            }
        }
        return true
    }

    private fun handleTwoFingers(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> twoFingers = false
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!twoFingers) {
                    twoFingers = true
                    twoFingersScrolled = false
                    twoFingerStartY = event.getY(0)
                    CrateNative.inputPointer(pointerX(event), pointerY(event), 0)
                    buttons = 0
                }
                return true
            }
        }
        if (!twoFingers) {
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount >= 2) {
            val steps = ((twoFingerStartY - event.getY(0)) / scrollStep).toInt()
            if (steps != 0) {
                CrateNative.inputScroll(0, steps)
                twoFingerStartY -= steps * scrollStep
                twoFingersScrolled = true
            }
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (!twoFingersScrolled) {
                CrateNative.inputPointer(pointerX(event), pointerY(event), 2)
                CrateNative.inputPointer(pointerX(event), pointerY(event), 0)
            }
            twoFingers = false
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!CrateVm.hasInput) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> {
                CrateNative.inputPointer(pointerX(event), pointerY(event), buttons)
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val dy = -event.getAxisValue(MotionEvent.AXIS_VSCROLL).roundToInt()
                val dx = event.getAxisValue(MotionEvent.AXIS_HSCROLL).roundToInt()
                if (dx != 0 || dy != 0) {
                    CrateNative.inputScroll(dx, dy)
                }
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = forwardKey(event, true)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = forwardKey(event, false)

    private fun forwardKey(event: KeyEvent, down: Boolean): Boolean {
        if (!CrateVm.hasInput) {
            return false
        }
        val keyCode = event.keyCode
        if (
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_MUTE ||
                keyCode == KeyEvent.KEYCODE_BACK
        ) {
            return false
        }
        val code = LinuxKeys.fromAndroid(keyCode)
        if (code == 0) {
            return false
        }
        CrateNative.inputKey(code, down)
        return true
    }

    override fun onCheckIsTextEditor(): Boolean = CrateVm.hasInput

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this@CrateDisplayView, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                val events =
                    KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                        .getEvents(text.toString().toCharArray())
                if (events != null) {
                    for (e in events) {
                        forwardKey(e, e.action == KeyEvent.ACTION_DOWN)
                    }
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return forwardKey(event, event.action == KeyEvent.ACTION_DOWN)
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                for (i in 0 until beforeLength) {
                    CrateNative.inputKey(LinuxKeys.BACKSPACE, true)
                    CrateNative.inputKey(LinuxKeys.BACKSPACE, false)
                }
                return true
            }
        }
    }
}

internal object LinuxKeys {
    const val BACKSPACE = 14

    private val letters =
        intArrayOf(30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50, 49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44)
    private val digits = intArrayOf(11, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    fun fromAndroid(keyCode: Int): Int {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
            return letters[keyCode - KeyEvent.KEYCODE_A]
        }
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            return digits[keyCode - KeyEvent.KEYCODE_0]
        }
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F10) {
            return 59 + (keyCode - KeyEvent.KEYCODE_F1)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_F11 -> 87
            KeyEvent.KEYCODE_F12 -> 88
            KeyEvent.KEYCODE_ESCAPE -> 1
            KeyEvent.KEYCODE_MINUS -> 12
            KeyEvent.KEYCODE_EQUALS -> 13
            KeyEvent.KEYCODE_DEL -> 14
            KeyEvent.KEYCODE_TAB -> 15
            KeyEvent.KEYCODE_LEFT_BRACKET -> 26
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> 28
            KeyEvent.KEYCODE_CTRL_LEFT -> 29
            KeyEvent.KEYCODE_SEMICOLON -> 39
            KeyEvent.KEYCODE_APOSTROPHE -> 40
            KeyEvent.KEYCODE_GRAVE -> 41
            KeyEvent.KEYCODE_SHIFT_LEFT -> 42
            KeyEvent.KEYCODE_BACKSLASH -> 43
            KeyEvent.KEYCODE_COMMA -> 51
            KeyEvent.KEYCODE_PERIOD -> 52
            KeyEvent.KEYCODE_SLASH -> 53
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 54
            KeyEvent.KEYCODE_ALT_LEFT -> 56
            KeyEvent.KEYCODE_SPACE -> 57
            KeyEvent.KEYCODE_CAPS_LOCK -> 58
            KeyEvent.KEYCODE_NUM_LOCK -> 69
            KeyEvent.KEYCODE_SCROLL_LOCK -> 70
            KeyEvent.KEYCODE_CTRL_RIGHT -> 97
            KeyEvent.KEYCODE_ALT_RIGHT -> 100
            KeyEvent.KEYCODE_MOVE_HOME -> 102
            KeyEvent.KEYCODE_DPAD_UP -> 103
            KeyEvent.KEYCODE_PAGE_UP -> 104
            KeyEvent.KEYCODE_DPAD_LEFT -> 105
            KeyEvent.KEYCODE_DPAD_RIGHT -> 106
            KeyEvent.KEYCODE_MOVE_END -> 107
            KeyEvent.KEYCODE_DPAD_DOWN -> 108
            KeyEvent.KEYCODE_PAGE_DOWN -> 109
            KeyEvent.KEYCODE_INSERT -> 110
            KeyEvent.KEYCODE_FORWARD_DEL -> 111
            KeyEvent.KEYCODE_META_LEFT -> 125
            KeyEvent.KEYCODE_META_RIGHT -> 126
            KeyEvent.KEYCODE_MENU -> 127
            else -> 0
        }
    }
}
