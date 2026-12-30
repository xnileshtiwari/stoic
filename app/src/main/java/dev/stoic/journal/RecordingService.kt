package dev.stoic.journal

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Owns the active session across screen lock and activity recreation. No start
 * intent can initiate microphone capture. It must come from the unlocked UI. */
class RecordingService : Service() {
    companion object {
        private const val CHANNEL="recording"
        private const val NOTICE=41
        var active:Recorder?=null
            private set

        fun begin(context:Context,recorder:Recorder) {
            check(active==null)
            active=recorder
            try {
                context.startForegroundService(Intent(context,RecordingService::class.java))
                recorder.start()
            }catch(e:Exception){
                end(context,recorder)
                throw e
            }
        }

        fun end(context:Context,recorder:Recorder) {
            recorder.pause()
            if(active===recorder) {
                active=null
                context.stopService(Intent(context,RecordingService::class.java))
            }
        }
    }

    private var wake:PowerManager.WakeLock?=null
    private var session:Recorder?=null
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val capture=active
        if(capture==null){stopSelf(startId);return START_NOT_STICKY}
        session=capture
        try{
            val notifications=getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL,"Recording",NotificationManager.IMPORTANCE_LOW))
            val launch=Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val open=PendingIntent.getActivity(this,0,launch,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice=NotificationCompat.Builder(this,CHANNEL)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Recording in progress")
                .setContentText("Open Stoic to pause or save.")
                .setContentIntent(open)
                .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
            val type=if(Build.VERSION.SDK_INT>=30)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this,NOTICE,notice,type)
            if(wake==null)wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Stoic:Recording").apply { acquire() }
        }catch(_:Exception){
            active=null
            capture.pause()
            android.widget.Toast.makeText(this,"Recording paused. Couldn’t start the microphone service.",android.widget.Toast.LENGTH_LONG).show()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    override fun onDestroy(){
        val old=session
        if(old!=null && old===active){
            active=null
            old.pause()
        }
        wake?.let { if(it.isHeld)it.release() }
        wake=null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
