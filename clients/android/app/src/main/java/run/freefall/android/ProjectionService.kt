package run.freefall.android

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicReference

/** User-consented full-display projection. Never saves screenshots; only one requested frame is copied. */
class ProjectionService : Service() {
    companion object {
        @Volatile var instance: ProjectionService? = null; private set
        val ready: Boolean get() = instance?.display != null
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("FreefallProjection")
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    @Volatile private var display: VirtualDisplay? = null
    private val requested = AtomicReference<((Bitmap?) -> Unit)?>(null)
    private var w = 0
    private var h = 0
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            FreefallService.instance?.stopSession(); stopSelf(); return START_NOT_STICKY
        }
        if (projection != null) { stopSelf(); return START_NOT_STICKY }
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("consent",Intent::class.java)
            else intent?.getParcelableExtra<Intent>("consent")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("freefall_screen","Freefall screen",NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this,2,Intent(this,ProjectionService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
            val note = Notification.Builder(this,"freefall_screen").setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Freefall screen sharing").setContentText("Screen capture active · Stop anytime")
                .setOngoing(true).addAction(Notification.Action.Builder(null,"Stop",stop).build()).build()
            startForeground(9,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            w = bounds.width(); h = bounds.height()
            require(w in 1..4096 && h in 1..4096)
            val mp = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK,data) ?: error("Projection denied")
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    // Reject app-only sharing or rotation: input coordinates must match the physical display.
                    if (width != w || height != h) stopSelf()
                }
            },main)
            worker.start()
            val ir = ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2)
            reader = ir
            ir.setOnImageAvailableListener({ source ->
                val image = try { source.acquireLatestImage() } catch (_: Exception) { null }
                if (image != null) image.use {
                    val consumer = requested.getAndSet(null) ?: return@use
                    val bitmap = try {
                        val plane = it.planes.first()
                        require(plane.pixelStride == 4 && it.width == w && it.height == h)
                        val row = w*4
                        val pixels = java.nio.ByteBuffer.allocate(row*h)
                        val src = plane.buffer
                        for (y in 0 until h) {
                            src.position(y*plane.rowStride)
                            val oldLimit = src.limit()
                            src.limit(y*plane.rowStride+row)
                            pixels.put(src); src.limit(oldLimit)
                        }
                        pixels.rewind()
                        Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
                    } catch (_: Exception) { null }
                    main.post { consumer(bitmap) }
                }
            },Handler(worker.looper))
            display = mp.createVirtualDisplay("Freefall",w,h,resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,ir.surface,null,null)
            instance = this
        } catch (_: Exception) { stopSelf() }
        return START_NOT_STICKY
    }

    fun capture(consumer: (Bitmap?) -> Unit) {
        if (display == null || !requested.compareAndSet(null,consumer)) { consumer(null); return }
        main.postDelayed({ if (requested.compareAndSet(consumer,null)) consumer(null) },500)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        if (bounds.width() != w || bounds.height() != h) stopSelf()
    }
    override fun onDestroy() {
        instance = null
        requested.getAndSet(null)?.invoke(null)
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        if (worker.isAlive) worker.quitSafely()
        super.onDestroy()
    }
}
