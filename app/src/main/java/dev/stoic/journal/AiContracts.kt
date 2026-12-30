package dev.stoic.journal

// All positions and durations are milliseconds on the original (untrimmed) timeline.
data class AiHit(val entryId:String, val title:String, val startMs:Long, val endMs:Long,
    val durationMs:Long, val added:Long, val embedded:Long, val score:Float = 0f, val indexedUntilMs:Long=durationMs)
data class AiFilter(val title:String="", val after:Long?=null, val before:Long?=null,
    val minDurationMs:Long?=null, val maxDurationMs:Long?=null)
data class AiStep(val label:String, val detail:String="", val thinking:Boolean=false)
data class AiTurn(val question:String, val answer:String="", val steps:List<AiStep> = emptyList(),
    val sources:List<AiHit> = emptyList())
data class AiThread(val id:String, val title:String, val turns:List<AiTurn> = emptyList())
data class AiProgress(val done:Int=0, val total:Int=0, val current:String="", val chunks:Int=0)
class AiError(val safeMessage:String): Exception(safeMessage)
interface AiTools {
    suspend fun search(query:String, filter:AiFilter):List<AiHit>
    suspend fun find(filter:AiFilter):List<AiHit>
    suspend fun audio(hit:AiHit):ByteArray // WAV
}
interface AiApi {
    suspend fun embedAudio(wav:ByteArray):FloatArray
    suspend fun embedText(text:String):FloatArray
    suspend fun chat(question:String, history:List<AiTurn>, tools:AiTools, update:(AiTurn)->Unit):AiTurn
}
// Gemini(key:String): AiApi
// AiIndex(vault:Vault) implements the following (caller uses Dispatchers.IO):
interface LocalIndex {
    suspend fun sync(entries:List<Entry>, api:AiApi, progress:(AiProgress)->Unit)
    fun progress(entries:List<Entry>):AiProgress
    fun prune(entries:List<Entry>) // remove deleted
    fun clear()
    fun tools(entries:List<Entry>,api:AiApi):AiTools
}

data class AiState(
    val ready:Boolean=false, val keyHint:String="", val enabled:Boolean=false,
    val autoIndex:Boolean=false, val indexing:Boolean=false, val paused:Boolean=false,
    val progress:AiProgress=AiProgress(), val totalMs:Long=0, val count:Int=0,
    val error:String="", val threads:List<AiThread> = emptyList(), val selected:String="",
    val busy:Boolean=false, val live:AiTurn?=null, val trial:Boolean=false, val trialMs:Long=0
)
interface AiActions {
    val state:AiState
    fun saveKey(key:String) // empty removes key and disables
    fun enable(value:Boolean) // explicit opt-in to AI
    fun startIndex(firstFive:Boolean) // all also enables automatic indexing
    fun pauseIndex()
    fun resumeIndex()
    fun deleteIndex()
    fun send(question:String)
    fun stopChat()
    fun select(id:String) // empty for new
    fun rename(id:String,title:String)
    fun deleteChat(id:String)
    fun dismissError()
}
// @Composable fun AiScreen(ai:AiActions, play:(AiHit)->Unit)
