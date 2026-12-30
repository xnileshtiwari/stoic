package dev.stoic.journal

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keep a user-started playback session alive when the display turns off.
 * The system notification never includes a journal title or audio metadata. */
class PlaybackService: Service() {
    companion object {
        private const val CHANNEL="playback"
        private const val PAUSE="dev.stoic.journal.PAUSE"
        private var owner:JournalModel?=null
        fun begin(context:Context,model:JournalModel){
            if(owner===model)return
            owner=model
            try { context.startForegroundService(Intent(context,PlaybackService::class.java)) }
            catch(e:Exception){ owner=null;throw e }
        }
        fun end(context:Context,model:JournalModel){
            if(owner!==model)return
            owner=null
            context.stopService(Intent(context,PlaybackService::class.java))
        }
    }
    private var wake:PowerManager.WakeLock?=null
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action==PAUSE || owner==null){
            owner?.pausePlayback()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL,"Playback",NotificationManager.IMPORTANCE_LOW))
            val pending=PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),pending)
            val pause=PendingIntent.getService(this,3,Intent(this,PlaybackService::class.java).setAction(PAUSE),pending)
            val notice=NotificationCompat.Builder(this,CHANNEL)
                .setSmallIcon(R.drawable.ic_play).setContentTitle("Playing audio")
                .setContentIntent(open).setSilent(true).setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .addAction(R.drawable.ic_pause,"Pause",pause).build()
            val type=if(Build.VERSION.SDK_INT>=29)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            ServiceCompat.startForeground(this,42,notice,type)
            if(wake==null)wake=getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Stoic:Playback").apply{acquire()}
        }catch(_:Exception){
            owner?.pausePlayback()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    override fun onTaskRemoved(rootIntent:Intent?){
        owner?.taskRemoved()
        stopSelf()
    }
    override fun onDestroy(){
        wake?.let{if(it.isHeld)it.release()}
        wake=null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
