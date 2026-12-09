package com.davidtorresrial.pacmanbot.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.davidtorresrial.pacmanbot.brain.BrainClient
import com.davidtorresrial.pacmanbot.core.MazeFrame
import com.davidtorresrial.pacmanbot.core.MazeVision
import com.davidtorresrial.pacmanbot.core.PacmanAI
import com.davidtorresrial.pacmanbot.debug.DebugRecorder
import com.davidtorresrial.pacmanbot.input.JoystickDriver

/**
 * The main loop: capture -> vision -> AI -> D-pad, at ~30 fps.
 *
 * The screen is mirrored with MediaProjection into an [ImageReader] at HALF resolution
 * (360x732 on the test phone): 4x fewer pixels and still ~19 px per maze cell. Analysis
 * runs on its own thread and disk writes on another, so saving a PNG never delays a frame.
 *
 * If the PC brain is connected ([BrainClient]), frames are sent there and its action is
 * executed instead; the local pipeline is the fallback.
 */
class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var analysisThread: HandlerThread? = null
    private var analysis: Handler? = null
    private var ioThread: HandlerThread? = null

    private val vision = MazeVision()
    private val ai = PacmanAI()
    private val brain = BrainClient()
    private lateinit var recorder: DebugRecorder
    private lateinit var joystick: JoystickDriver

    private var scaledWidth = 0
    private var scaledHeight = 0

    // Reused every frame. Allocating 1-2 bitmaps per frame produced ~20 MB/s of garbage
    // and 500 ms GC pauses; reusing them is what made the loop steady.
    private var reuseFull: Bitmap? = null    // with ImageReader row padding
    private var reuseCrop: Bitmap? = null    // cropped to the exact width
    private var cropCanvas: Canvas? = null
    private var pixels = IntArray(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PacmanBot is running")
            .setContentText("Analysing the screen in real time")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(NOTIFICATION_ID, notification)

        analysisThread = HandlerThread("PacmanAnalysis").apply { start() }
        analysis = Handler(analysisThread!!.looper)
        ioThread = HandlerThread("PacmanIO").apply { start() }
        val io = Handler(ioThread!!.looper)

        recorder = DebugRecorder({ getExternalFilesDir(null) }, io, vision, ai)

        setupProjection(resultCode, data)
        startLoop()
        return START_NOT_STICKY
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        @Suppress("DEPRECATION")
        val display = (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getMetrics(metrics)
        // Gestures use PHYSICAL coordinates (including system bars), not the usable area.
        val real = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(real)
        Log.d(TAG, "screen usable=${metrics.widthPixels}x${metrics.heightPixels} physical=${real.widthPixels}x${real.heightPixels}")

        joystick = JoystickDriver(real.widthPixels, real.heightPixels) { move, hold ->
            lastFrame?.let { recorder.onPress(move, hold, it, lastShot) }
        }

        scaledWidth = (metrics.widthPixels * SCALE).toInt()
        scaledHeight = (metrics.heightPixels * SCALE).toInt()
        imageReader = ImageReader.newInstance(scaledWidth, scaledHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PacmanCapture", scaledWidth, scaledHeight, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader?.surface, null, analysis
        )
    }

    private fun startLoop() {
        analysis?.postDelayed(object : Runnable {
            override fun run() {
                val start = System.currentTimeMillis()
                processFrame()
                val elapsed = System.currentTimeMillis() - start
                analysis?.postDelayed(this, (33L - elapsed).coerceAtLeast(4L))   // ~30 fps
            }
        }, 250)
    }

    // Context for the press logger (set before the joystick is driven).
    private var lastFrame: MazeFrame? = null
    private var lastShot: Bitmap? = null

    private fun processFrame() {
        val start = System.currentTimeMillis()
        val image = imageReader?.acquireLatestImage() ?: return
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * scaledWidth
            val paddedW = scaledWidth + rowPadding / pixelStride

            var full = reuseFull
            if (full == null || full.width != paddedW || full.height != scaledHeight) {
                full?.recycle()
                full = Bitmap.createBitmap(paddedW, scaledHeight, Bitmap.Config.ARGB_8888)
                reuseFull = full
            }
            plane.buffer.rewind()
            full.copyPixelsFromBuffer(plane.buffer)

            // Crop the row padding so the grid lines up (exact width).
            val bitmap = if (paddedW != scaledWidth) {
                var crop = reuseCrop
                if (crop == null || crop.width != scaledWidth || crop.height != scaledHeight) {
                    crop?.recycle()
                    crop = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
                    reuseCrop = crop
                    cropCanvas = Canvas(crop)
                }
                cropCanvas!!.drawBitmap(full, 0f, 0f, null)
                crop
            } else full

            val w = bitmap.width
            val h = bitmap.height
            if (pixels.size != w * h) pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

            // Remote brain first; local pipeline as fallback.
            val pcAction = brain.sendFrame(pixels, w, h)
            if (pcAction >= 0) {
                joystick.execute(pcAction)
                return
            }

            val frame = vision.analyze(pixels, w, h, 1f / SCALE)
            val move = ai.solve(frame)
            lastFrame = frame
            lastShot = bitmap

            Log.d(TAG, "${System.currentTimeMillis() - start}ms mode=${ai.dbgMode} food=${frame.foodCount} " +
                "player=(${frame.playerCol},${frame.playerRow}) ghost=(${frame.ghostCol},${frame.ghostRow})" +
                "${if (frame.ghostEdible) " EDIBLE" else ""} route=[${ai.dbgPath}] -> $move")

            if (frame.menu) joystick.onMenu() else joystick.drive(move, ai.holdTurn, frame)
            recorder.onFrame(bitmap, frame, move, SCALE)
        } catch (e: Exception) {
            Log.e(TAG, "analysis error", e)
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analysis?.removeCallbacksAndMessages(null)
        analysisThread?.quitSafely()
        ioThread?.quitSafely()
        virtualDisplay?.release()
        mediaProjection?.stop()
        brain.close()
        reuseFull?.recycle(); reuseFull = null
        reuseCrop?.recycle(); reuseCrop = null
        cropCanvas = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Screen capture", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "PacmanBot"
        const val EXTRA_RESULT_CODE = "RESULT_CODE"
        const val EXTRA_DATA = "DATA"
        private const val CHANNEL_ID = "ScreenCaptureChannel"
        private const val NOTIFICATION_ID = 1
        /** Capture at half resolution. */
        private const val SCALE = 0.5f
    }
}
