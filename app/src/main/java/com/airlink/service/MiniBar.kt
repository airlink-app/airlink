package com.airlink.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** A small bar at the bottom of the screen while AirLink is slid away. Tap or swipe up to return. */
class MiniBar(private val context: Context, private val onOpen: () -> Unit) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private lateinit var label: TextView
    private lateinit var progress: ProgressBar

    val shown get() = view != null

    fun show(text: String, percent: Int) {
        if (!Settings.canDrawOverlays(context)) return
        if (view == null) add()
        label.text = text
        progress.setProgress(percent, true)
    }

    fun hide() {
        view?.let { runCatching { windows.removeView(it) } }
        view = null
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun add() {
        label = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Color.WHITE)
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 37, 38, 43))
                setStroke(dp(1), Color.argb(90, 255, 255, 255))
                cornerRadius = dp(28).toFloat()
            }
            addView(label, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(progress, LinearLayout.LayoutParams.MATCH_PARENT, dp(14))
            isClickable = true
            setOnClickListener { onOpen() }
        }
        var startY = 0f
        bar.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> startY = event.rawY
                MotionEvent.ACTION_UP -> {
                    if (startY - event.rawY > dp(24) || kotlin.math.abs(startY - event.rawY) < dp(8)) v.performClick()
                }
            }
            true
        }
        val params = WindowManager.LayoutParams(
            context.resources.displayMetrics.widthPixels - dp(48),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }
        if (runCatching { windows.addView(bar, params) }.isSuccess) view = bar
    }
}
