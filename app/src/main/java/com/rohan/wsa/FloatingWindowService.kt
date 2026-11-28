package com.rohan.wsa

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Shows a draggable floating control panel over other apps.
 * The panel has Start, Stop, Status and a collapse/expand toggle.
 */
class FloatingWindowService : Service() {

    companion object {
        const val ACTION_UPDATE_STATUS = "com.rohan.wsa.UPDATE_STATUS"
        const val EXTRA_STATUS = "status"
        @Volatile var instance: FloatingWindowService? = null
    }

    private lateinit var wm: WindowManager
    private lateinit var floatView: View
    private lateinit var tvStatus: TextView
    private lateinit var panelBody: LinearLayout
    private lateinit var btnCollapse: ImageButton
    private var collapsed = false

    private val handler = Handler(Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            updateStatusText()
            handler.postDelayed(this, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        floatView = LayoutInflater.from(this).inflate(R.layout.floating_panel, null)
        tvStatus = floatView.findViewById(R.id.float_status)
        panelBody = floatView.findViewById(R.id.panel_body)
        btnCollapse = floatView.findViewById(R.id.btn_collapse)

        // Wire buttons
        floatView.findViewById<View>(R.id.float_btn_start).setOnClickListener {
            (applicationContext as? WsaApp)?.requestStart()
        }
        floatView.findViewById<View>(R.id.float_btn_stop).setOnClickListener {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        }
        floatView.findViewById<View>(R.id.float_btn_close).setOnClickListener {
            stopSelf()
        }
        btnCollapse.setOnClickListener {
            collapsed = !collapsed
            panelBody.visibility = if (collapsed) View.GONE else View.VISIBLE
            btnCollapse.setImageResource(
                if (collapsed) android.R.drawable.arrow_down_float
                else android.R.drawable.arrow_up_float
            )
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 200
        }

        wm.addView(floatView, params)
        makeDraggable(floatView, params)
        handler.post(statusTicker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UPDATE_STATUS) {
            intent.getStringExtra(EXTRA_STATUS)?.let { tvStatus.text = it }
        }
        return START_STICKY
    }

    private fun updateStatusText() {
        val tap = if (TapService.instance != null) "✓" else "✗"
        val bot = if (CaptureService.running) "▶ Running" else "■ Stopped"
        val last = Bot.debug
        tvStatus.text = "Tap: $tap | Bot: $bot\n$last"
    }

    private fun makeDraggable(view: View, params: WindowManager.LayoutParams) {
        var initX = 0
        var initY = 0
        var initTouchX = 0f
        var initTouchY = 0f

        view.findViewById<View>(R.id.drag_handle).setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    initTouchX = event.rawX
                    initTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - initTouchX).toInt()
                    params.y = initY + (event.rawY - initTouchY).toInt()
                    wm.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacks(statusTicker)
        try { wm.removeView(floatView) } catch (_: Exception) {}
        super.onDestroy()
    }
}
