package dev.stoic.journal

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** The unlocked controller owns the work. No worker can open the vault after a cold start. */
class IndexService:Service() {
    companion object {
        private const val CHANNEL="journal-search"
        private const val PAUSE="dev.stoic.journal.INDEX_PAUSE"
        private var owner:AiController?=null
        internal fun start(context:Context, controller:AiController) {
            owner=controller
            try { context.startForegroundService(Intent(context,IndexService::class.java)) }
            catch(e:Exception){ owner=null; throw AiError("Open Stoic to resume indexing.") }
        }
        internal fun end(context:Context, controller:AiController) {
            if(owner!==controller)return
            owner=null
            context.stopService(Intent(context,IndexService::class.java))
        }
    }
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action==PAUSE || owner==null) {
            owner?.pauseIndex()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL,"Journal search",NotificationManager.IMPORTANCE_LOW))
            val immutable=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open=PendingIntent.getActivity(this,5,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),immutable)
            val pause=PendingIntent.getService(this,6,Intent(this,IndexService::class.java).setAction(PAUSE),immutable)
            val notice=NotificationCompat.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_ai)
                .setContentTitle("Indexing audio for Ask AI").setContentIntent(open).setOngoing(true)
                .setSilent(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .addAction(R.drawable.ic_pause,"Pause",pause).build()
            val type=if(Build.VERSION.SDK_INT>=29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this,43,notice,type)
        } catch(_:Exception) { owner?.pauseIndex(); stopSelf(startId) }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId:Int,fgsType:Int){ owner?.pauseIndex(); stopSelf() }
}
