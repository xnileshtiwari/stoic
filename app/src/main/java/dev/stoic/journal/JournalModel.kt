package dev.stoic.journal

import android.app.Application
import android.content.Context
import android.media.*
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import javax.crypto.AEADBadTagException

enum class Page { LOCK, JOURNAL, ASK, PLAYER, RECORD }
enum class Sheet { MENU, NAME, DELETE, DISCARD, SETTINGS, IMPORT, RESULT, ENABLE, DISABLE }
val speeds=listOf(.5f,.75f,1f,1.25f,1.5f,1.75f,2f)

class JournalModel(private val app: Application): AndroidViewModel(app) {
    private val dir=app.noBackupFilesDir
    private var vault: Vault?=null
    internal var ai by mutableStateOf<AiController?>(null)
        private set
    var fromChat by mutableStateOf(false)
        private set
    var setup by mutableStateOf(!Vault.exists(dir))
    var page by mutableStateOf(Page.LOCK)
    var sheet by mutableStateOf<Sheet?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf("")
    var entries by mutableStateOf(emptyList<Entry>())
    var current by mutableStateOf<Entry?>(null)
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")
    private var background=false
    private var relock=false
    var recorder by mutableStateOf(RecordingService.active)
    var paused by mutableStateOf(false)
    var recorded by mutableLongStateOf(0L)
    var graph by mutableStateOf(emptyList<FloatArray>())
    private var meter: Job?=null
    var timeline by mutableStateOf<Timeline?>(null)
    var position by mutableLongStateOf(0)
    var rate by mutableFloatStateOf(1f)
    var playing by mutableStateOf(false)
    var ready by mutableStateOf(false)
    var speechPreferred by mutableStateOf(true)
    private var player: MediaPlayer?=null
    private var progress: Job?=null
    private var analysis: Job?=null
    private var stream:StreamPlayer?=null
    var scannedMs by mutableLongStateOf(0L)
        private set
    var buffering by mutableStateOf(false)
        private set
    suspend fun preview(clip:Clip,at:Long,length:Long):IntArray {
        val v=requireNotNull(vault)
        return withContext(Dispatchers.IO){previewPeaks(v,clip,at,length){ensureActive()}}
    }
    var preparingSpeech by mutableStateOf(false)
        private set
    private fun stopAnalysis(){
        analysis?.cancel();analysis=null;preparingSpeech=false
    }
    private fun readModel()=app.assets.open("silero.onnx").use{it.readBytes()}
    private val manager=app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val audioFocus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { if (it<0) pausePlayback() }.build()

    fun message(s:String) = Toast.makeText(app,s,Toast.LENGTH_SHORT).show()
    private fun operation(block:suspend ()->Unit) {
        if (busy) return
        busy=true
        viewModelScope.launch {
            try { block() }
            catch(e:CancellationException){ throw e }
            catch(_:AEADBadTagException){ error="Incorrect password or unreadable journal." }
            catch(_:Exception){
                if (page==Page.LOCK) error="Unable to open local storage. Please try again."
                else message("Couldn’t save changes. Check available storage.")
            } finally { busy=false; if(relock){relock=false;lock()} }
        }
    }
    private val biometrics = Biometric(dir)
    var fingerprint by mutableStateOf(biometrics.enabled)
        private set
    private var biometricSignal: android.os.CancellationSignal? = null
    private val preferences=app.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    var darkOverride by mutableStateOf(if(preferences.contains("dark"))preferences.getBoolean("dark",false) else null)
        private set
    fun setDark(value:Boolean){
        darkOverride=value
        preferences.edit().putBoolean("dark",value).apply()
    }
    var chosen by mutableStateOf<List<Incoming>>(emptyList())
    var importing by mutableStateOf("")
    var stopImport by mutableStateOf(false)
    var report by mutableStateOf("")
    var failedNames by mutableStateOf(emptyList<String>())
    private var resumeImport=false

    fun selected(uris:List<android.net.Uri>){
        chosen=uris.distinct().filter{it.scheme=="content"}.map{Incoming(uri=it)}
        if(chosen.isEmpty())return
        if(vault!=null)sheet=Sheet.IMPORT
        else resumeImport=true
    }
    fun importSelected()=operation {
        sheet=null
        val v=vault!!
        val batch=chosen
        var added=0
        var duplicates=0
        var unfiltered=0
        val failures=mutableListOf<String>()
        stopImport=false
        try{
            val model by lazy { readModel() }
            for((index,item) in batch.withIndex()){
                if(stopImport||background)break
                importing="Importing ${index+1} of ${batch.size}"
                try{
                    val existing=entries
                    val itemAdded=withContext(Dispatchers.IO){importAudio(app,v,item,existing){model}}
                    if(itemAdded==null)duplicates++ else {
                        entries=existing+itemAdded
                        added++
                        if(itemAdded.clips.any{it.analysisFailed})unfiltered++
                    }
                }catch(e:CancellationException){throw e}
                catch(_:Exception){
                    failures.add(runCatching {item.nameAndTime(app).first}.getOrDefault("File ${index+1}"))
                }
            }
            val left=batch.size-added-duplicates-failures.size
            report=buildString{
                append("$added imported")
                if(duplicates>0)append(" · $duplicates already in Stoic")
                if(failures.isNotEmpty())append(" · ${failures.size} failed")
                if(left>0)append(" · $left remaining")
                if(unfiltered>0)append("\n$unfiltered imported with original audio only.")
            }
            failedNames=failures
            sheet=Sheet.RESULT
        } finally {
            if(added>0)ai?.changed(entries)
            importing="";chosen=emptyList();stopImport=false
        }
    }
    fun biometric(activity:android.app.Activity,enable:Boolean) {
        if(busy||background||biometricSignal!=null)return
        val active=if(enable)vault?:return else null
        val signal=android.os.CancellationSignal()
        biometricSignal=signal
        sheet=null
        error=""
        biometrics.prompt(activity,signal,active,{raw->
            biometricSignal=null
            if(!background && !signal.isCanceled){
                if(raw==null){fingerprint=true;message("Fingerprint unlock enabled")}
                else operation { enter {Vault.fromBiometric(dir,raw)} }
            } else raw?.fill(0)
        },{msg->
            biometricSignal=null
            if(enable){if(msg.isNotEmpty())message(msg)} else error=msg
        })
    }
    fun disableFingerprint(){
        runCatching{biometrics.disable()}.onSuccess{
            fingerprint=false;sheet=null;message("Fingerprint unlock disabled")
        }.onFailure{message("Couldn’t update fingerprint settings.")}
    }
    fun cancelPrompt(){biometricSignal?.cancel();biometricSignal=null}
    fun unlock(password: String) = operation {
        cancelPrompt()
        enter { Vault.open(dir,password.toCharArray(),setup) }
    }
    private suspend fun enter(open:()->Pair<Vault,List<Entry>>) {
        val (opened,records)=withContext(Dispatchers.IO) {
            val result=open()
            val ids=result.second.flatMap { e->e.clips.flatMap {
                if(it.encodedBytes>0)listOf(it.id,it.originalId) else listOf(it.id)
            } }.toSet() + recorder?.id
            dir.listFiles()?.filter { it.extension=="pcmx" && it.nameWithoutExtension !in ids }?.forEach { it.delete() }
            result
        }
        setup=false; error=""; vault=opened; entries=records
        ai=AiController(app,opened,records)
        current=records.find { it.id==recorder?.parentId }
        page=if(recorder==null) Page.JOURNAL else Page.RECORD
        recorder?.let { capture->
            paused=!capture.running
            graph=capture.graph()
            recorded=capture.samples*1000/HZ
            if(!paused)meter(capture)
        }
        if(resumeImport && page==Page.JOURNAL && chosen.isNotEmpty())sheet=Sheet.IMPORT
        resumeImport=false
    }
    fun onStart(){ background=false }
    fun onStop() {
        background=true
        cancelPrompt()
        if(importing.isNotEmpty())stopImport=true
        // onStop also runs for screen-off and app switching. Authentication
        // belongs to this task, so keep the current player and journal intact.
    }
    fun taskRemoved(){
        releasePlayer()
        if(!busy)lock() else relock=true
    }
    fun lock() {
        if(busy)return
        releasePlayer()
        ai?.close();ai=null;fromChat=false
        graph=emptyList()
        cancelPrompt();failedNames=emptyList();report=""
        entries=emptyList(); current=null; vault=null; query=""; searching=false
        sheet=null; error=""; page=Page.LOCK
    }
    fun home(){
        releasePlayer(); sheet=null; current=null; page=Page.JOURNAL;fromChat=false
    }
    fun back(){
        if(busy)return
        when {
            sheet!=null -> sheet=null
            preparingSpeech && timeline?.filtered!=true -> selectAudio(false)
            page==Page.RECORD -> {pauseRecord();sheet=Sheet.DISCARD}
            page==Page.JOURNAL && searching -> {query="";searching=false}
            page==Page.PLAYER && fromChat -> {
                releasePlayer();current=null;page=Page.ASK;fromChat=false
            }
            else -> home()
        }
    }
    fun options(entry:Entry){
        if(preparingSpeech)selectAudio(false)
        pausePlayback(); current=entry;sheet=Sheet.MENU
    }
    fun rename(title:String)=operation {
        val old=current!!
        val next=old.copy(title=title,edited=System.currentTimeMillis())
        val list=entries.map { if(it.id==old.id)next else it }
        withContext(Dispatchers.IO){ vault!!.save(list) }
        current=next; entries=list; ai?.changed(list); sheet=null
    }
    fun delete()=operation {
        val old=current!!
        releasePlayer()
        val list=entries.filterNot { it.id==old.id }
        val v=vault!!
        withContext(Dispatchers.IO){
            v.save(list)
            old.clips.forEach { v.file(it.id).delete(); if(it.encodedBytes>0)v.file(it.originalId).delete() }
        }
        entries=list; ai?.changed(list); home()
    }
    fun startRecord(base:Entry?) {
        if(busy||background||recorder!=null||vault==null)return
        sheet=null;pausePlayback()
        var capture:Recorder?=null
        try {
            capture=Recorder(vault!!,base?.id)
            RecordingService.begin(app,capture)
            capture.analyze(app)
            releasePlayer()
            current=base; recorder=capture; paused=false
            graph=emptyList();recorded=0;page=Page.RECORD;meter(capture)
        } catch(_:Exception) {
            capture?.let {RecordingService.end(app,it);it.discard()}
            message("Microphone unavailable. Check permission and storage.")
        }
    }
    private fun meter(capture:Recorder) {
        meter?.cancel()
        meter=viewModelScope.launch {
            while(capture.running) {
                if(!background && page==Page.RECORD){
                    recorded=capture.samples*1000/HZ
                    graph=capture.graph()
                    delay(65)
                } else delay(500)
            }
            if(recorder===capture && !paused) {
                paused=true
                RecordingService.end(app,capture)
                if(capture.failed)message("Recording stopped. Check the microphone and storage.")
            }
        }
    }
    fun pauseRecord(){
        val r=recorder?:return
        meter?.cancel();RecordingService.end(app,r);paused=true;recorded=r.samples*1000/HZ
    }
    fun resumeRecord(){
        val r=recorder?:return
        if(background || page!=Page.RECORD)return
        try{RecordingService.begin(app,r);paused=false;meter(r)}
        catch(_:Exception){message("Couldn’t resume recording.")}
    }
    fun discard(){
        val old=current
        meter?.cancel();recorder?.let{RecordingService.end(app,it);it.discard()};recorder=null;graph=emptyList();sheet=null
        if(old!=null)openEntry(old) else home()
    }
    fun requestSave(){
        pauseRecord()
        if(recorded<250){message("Record a little longer first.");return}
        if(current==null) sheet=Sheet.NAME else saveRecording(current!!.title)
    }
    fun saveRecording(title:String)=operation {
        val capture=recorder!!
        val old=current
        val v=vault!!
        sheet=null
        val (entry,list)=withContext(Dispatchers.IO) {
            val part=capture.finish()
            val completed=runCatching {
                part.copy(speech=capture.speech())
            }.getOrElse { part.copy(analysisFailed=true) }
            val base=if(old?.pending==true) {
                listOf(prepareOriginal(v,old.clips.first(),::readModel){})
            } else old?.clips.orEmpty()
            val next=old?.copy(edited=System.currentTimeMillis(),clips=base+completed)
                ?:Entry(newId(),title,part.added,part.added,listOf(completed))
            val records=if (old==null) listOf(next)+entries else entries.map { if(it.id==next.id)next else it }
            v.save(records)
            next to records
        }
        entries=list;ai?.changed(list);recorder=null;graph=emptyList();searching=false;query=""
        if(!relock)openEntry(entry,false,old?.duration?:0L)
    }
    private fun releasePlayer(){
        stopAnalysis()
        stream=null;buffering=false
        PlaybackService.end(app,this)
        progress?.cancel()
        player?.release();player=null
        manager.abandonAudioFocusRequest(audioFocus)
        timeline=null;playing=false;ready=false
    }
    fun openCitation(hit:AiHit){
        val entry=entries.find { it.id==hit.entryId }
        if(entry==null){message("This recording was deleted.");return}
        fromChat=true
        openEntry(entry,true,hit.startMs,forceOriginal=true)
    }
    fun openEntry(entry:Entry,autoplay:Boolean=false,original:Long=0,forceOriginal:Boolean=false){
        releasePlayer()
        current=entry;page=Page.PLAYER;sheet=null
        val useSpeech=!forceOriginal&&speechPreferred&&entry.clips.any{it.speech.isNotEmpty()}
        val t=Timeline(entry,useSpeech)
        timeline=t;position=t.seekOriginal(original).coerceIn(0,t.duration)
        if(autoplay)runCatching { PlaybackService.begin(app,this) }
        val p=MediaPlayer()
        player=p
        try{
            p.setAudioAttributes(attributes)
            val encoded=entry.compressed
            if(encoded!=null && !useSpeech)p.setDataSource(OriginalSource(vault!!,encoded))
            else p.setDataSource(JournalSource(vault!!,t))
            p.setOnPreparedListener {
                if(player===it) {
                    ready=true
                    if(position>0)it.seekTo(position,MediaPlayer.SEEK_CLOSEST)
                    if(autoplay)startPlayback()
                }
            }
            p.setOnCompletionListener {
                if(player===it){
                    PlaybackService.end(app,this)
                    progress?.cancel();playing=false;position=0
                    it.seekTo(0);manager.abandonAudioFocusRequest(audioFocus)
                }
            }
            p.setOnErrorListener { mp,_,_ ->
                if(player===mp){ready=false;pausePlayback();message("Unable to play this recording.")}
                true
            }
            p.prepareAsync()
        } catch(_:Exception){PlaybackService.end(app,this);message("Unable to open audio.")}
    }
    private var resumeAfterAnalysis=false
    private fun analyzeImport(entry:Entry) {
        if(preparingSpeech || busy)return
        val v=vault?:return
        val requested=position
        val resume=playing
        resumeAfterAnalysis=resume
        if(resume){
            progress?.cancel()
            player?.pause()
            playing=false
        }
        scannedMs=0
        preparingSpeech=true
        analysis=viewModelScope.launch {
            val owner=coroutineContext.job
            fun show(t:Timeline,complete:Boolean) {
                val live=stream
                if(live==null) {
                    player?.release();player=null
                    stream=StreamPlayer(v,t).also{it.finished=complete}
                    position=t.seekOriginal(requested).let{if(it>=t.duration)0L else it}
                    timeline=t;ready=true
                    if(resumeAfterAnalysis)startPlayback()
                } else {
                    live.timeline=t
                    live.finished=complete
                    timeline=t
                }
            }
            try {
                val clip=withContext(Dispatchers.IO){
                    streamOriginal(v,entry.clips.single(),::readModel,{ensureActive()}) { samples,part->
                        val scanned=samples*1000/HZ
                        val preview=part?.takeIf{scanned>requested+700}?.let{Timeline(entry.copy(clips=listOf(it)),true)}
                        viewModelScope.launch update@{
                            if(analysis!==owner || !owner.isActive || current!==entry || relock)return@update
                            scannedMs=scanned.coerceAtMost(entry.duration)
                            if(preview!=null && preview.duration>preview.seekOriginal(requested)+100)show(preview,false)
                        }
                    }
                }
                ensureActive()
                if(relock || page!=Page.PLAYER || current!==entry || busy || vault!==v)return@launch
                val updated=entry.copy(clips=listOf(clip))
                val list=entries.map{if(it.id==entry.id)updated else it}
                // Do not interrupt the stream during the final index commit.
                busy=true
                try {
                    withContext(Dispatchers.IO){v.save(list)}
                    entries=list;ai?.changed(list)
                    current=updated
                    if(!relock) {
                        speechPreferred=clip.speech.isNotEmpty()
                        if(speechPreferred)show(Timeline(updated,true),true)
                        else {
                            message(if(clip.analysisFailed)"Speech detection unavailable." else "No speech detected.")
                            openEntry(updated,resumeAfterAnalysis,requested)
                        }
                    }
                } finally { busy=false; if(relock){relock=false;lock()} }
            } catch(e:CancellationException){throw e}
            catch(_:Exception){
                if(!relock && page==Page.PLAYER){
                    message("Couldn’t prepare speech. Original audio is available.")
                    openEntry(entry,if(stream==null)resumeAfterAnalysis else playing,timeline?.originalAt(position)?:requested)
                }
            } finally { if(analysis===owner){preparingSpeech=false;analysis=null} }
        }
    }
    fun selectAudio(filter:Boolean) {
        val old=timeline?:return
        if(busy)return
        if(!filter && preparingSpeech && !old.filtered){
            stopAnalysis()
            if(resumeAfterAnalysis)startPlayback()
            return
        }
        if(!filter)stopAnalysis()
        if(filter && old.filtered)return
        if(filter && old.entry.pending){analyzeImport(old.entry);return}
        if(filter && current!!.clips.none { it.speech.isNotEmpty() }){
            message(if(current!!.clips.any { it.analysisFailed })"Speech detection unavailable." else "No speech detected. Original selected.")
            return
        }
        speechPreferred=filter
        if(old.filtered==filter)return
        openEntry(current!!,playing,old.originalAt(position))
    }
    fun seek(ms:Long){
        val t=timeline?:return
        position=ms.coerceIn(0,t.duration)
        if(stream!=null && playing)startPlayback()
        else if(ready)player?.seekTo(position,MediaPlayer.SEEK_CLOSEST)
    }
    fun changeSpeed(value:Float) {
        rate=value
        stream?.speed=value
        if(playing)runCatching { player?.playbackParams=PlaybackParams().setSpeed(value).setPitch(1f) }
            .onFailure { message("Playback speed unavailable.") }
    }
    fun startPlayback(){
        val live=stream
        if(!ready || (live==null && player==null))return
        if(manager.requestAudioFocus(audioFocus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){
            PlaybackService.end(app,this)
            message("Audio is in use.");return
        }
        try {
            PlaybackService.begin(app,this)
            if(position>=(timeline?.duration?:0)-10){
                if(live==null)seek(0) else if(live.finished)position=0
            }
            if(live!=null){
                progress?.cancel()
                val from=position
                live.speed=rate
                playing=true
                progress=viewModelScope.launch {
                    try{
                        val owner=coroutineContext.job
                        withContext(Dispatchers.IO){
                            live.play(attributes,from){ms,waiting->
                                viewModelScope.launch {
                                    if(owner.isActive && stream===live){
                                        position=ms;buffering=waiting
                                    }
                                }
                            }
                        }
                        if(stream===live){pausePlayback();position=0}
                    }catch(e:CancellationException){throw e}
                    catch(_:Exception){pausePlayback();message("Couldn’t play speech. Try Original.")}
                }
                return
            }
            val p=player?:return
            p.start();playing=true;changeSpeed(rate)
            progress?.cancel()
            progress=viewModelScope.launch {
                while(playing && p===player) {
                    delay(70)
                    if(playing && p===player)position=p.currentPosition.toLong()
                }
            }
        }catch(_:Exception){pausePlayback();message("Couldn’t play audio.")}
    }
    fun pausePlayback() {
        resumeAfterAnalysis=false
        PlaybackService.end(app,this)
        progress?.cancel()
        if(playing)runCatching { player?.pause() }
        playing=false;buffering=false;manager.abandonAudioFocusRequest(audioFocus)
    }
    override fun onCleared(){
        ai?.close();ai=null
        meter?.cancel();releasePlayer()
        vault=null;entries=emptyList();current=null;sheet=null;page=Page.LOCK
        if(recorder!==RecordingService.active && !busy)recorder?.discard()
    }
}
