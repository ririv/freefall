package run.freefall.android

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** Started from the visible Activity after user consent. No audio is recorded here;
 * this foreground service provides the visible microphone session notification. */
class MicService : Service() {
    companion object { @Volatile var ready = false; private set }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            FreefallService.instance?.stopSession()
            stopSelf()
            return START_NOT_STICKY
        }
        if (FreefallService.instance == null) { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("freefall_mic","Freefall microphone",NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this,1,Intent(this,MicService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this,"freefall_mic")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Freefall session")
            .setContentText("Microphone records only while you hold Talk").setOngoing(true)
            .setContentIntent(open).addAction(Notification.Action.Builder(null,"Stop",stop).build()).build()
        try {
            startForeground(8,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            ready = true
        } catch (_: SecurityException) { FreefallService.instance?.stopSession(); stopSelf() }
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { ready = false; super.onDestroy() }
}
