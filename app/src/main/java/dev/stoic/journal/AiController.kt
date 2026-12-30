package dev.stoic.journal

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.*

/** Main-thread session. A lock drops the session and cancels its network jobs.
 * Only already requested encrypted disk commits may finish after locking. */
internal class AiController(
    private val app:Context?,
    vault:Vault,
    initial:List<Entry>,
    private val apiFor:(String)->AiApi = { Gemini(it) },
    private val index:LocalIndex = AiIndex(vault)
):AiActions {
    override var state by mutableStateOf(AiState())
        private set
    private val store=AiStore(vault)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var prefs=AiPrefs()
    private var entries=initial
    private var worker:Job?=null
    private var chat:Job?=null
    private var lastWrite:Job?=null
    private var clearing=false

    init {
        scope.launch {
            try {
                val (settings,history)=withContext(AiStore.lane) { store.settings() to store.history() }
                prefs=settings
                state=state.copy(ready=true,threads=history,selected=history.firstOrNull()?.id.orEmpty())
                reflect()
                refresh()
            } catch(e:Exception) {
                if(e is CancellationException)throw e
                state=AiState(error="Couldn’t open AI settings or chats. Lock and unlock to retry.")
            }
        }
    }
    private fun newest()=entries.sortedByDescending { it.added }.take(5)
    private fun selectedAudio():List<Entry> {
        if(prefs.auto)return entries
        // Freeze both the IDs and clip counts at consent. Never silently include
        // subsequent extensions or another entry replacing a deleted trial item.
        return entries.mapNotNull { e ->
            prefs.trial[e.id]?.let { count -> e.copy(clips=e.clips.take(count)) }
        }
    }
    private fun reflect() {
        state=state.copy(enabled=prefs.enabled,autoIndex=prefs.auto,paused=prefs.paused,
            keyHint=if(prefs.key.isEmpty())"" else "•••• "+prefs.key.takeLast(4),
            count=entries.size,totalMs=entries.sumOf { it.duration },trialMs=newest().sumOf { it.duration },
            trial=prefs.trial.isNotEmpty())
    }
    private fun commit(block:()->Unit) {
        lastWrite=CoroutineScope(AiStore.lane).launch {
            try { block() }
            catch(_:Exception) { scope.launch {
                halt(); stopChat()
                state=state.copy(error="Couldn’t save AI changes. Check storage and try again.")
            } }
        }
    }
    private fun configure(next:AiPrefs) {
        prefs=next
        reflect()
        commit { store.save(next) }
    }
    private fun history(list:List<AiThread>, id:String) {
        state=state.copy(threads=list,selected=id)
        commit { store.saveHistory(list) }
    }
    private fun halt() {
        worker?.cancel();worker=null
        app?.let { IndexService.end(it,this) }
        state=state.copy(indexing=false)
    }
    fun close() {
        halt();scope.cancel()
        state=AiState();prefs=AiPrefs();entries=emptyList()
    }
    fun changed(list:List<Entry>) {
        if(entries.any { old -> list.none { it.id==old.id } })stopChat()
        entries=list
        if(!state.ready)return
        reflect()
        refresh()
    }
    private fun refresh() {
        halt()
        if(clearing || !state.ready)return
        val all=entries
        val approved=selectedAudio()
        val job=scope.launch(start=CoroutineStart.LAZY) {
            val owner=coroutineContext.job
            try {
                lastWrite?.join()
                val current=withContext(AiStore.lane) {
                    index.prune(all)
                    index.progress(approved)
                }
                state=state.copy(progress=current)
                if(!prefs.enabled || prefs.paused || prefs.key.isEmpty() || current.done==current.total)return@launch
                app?.let { IndexService.start(it,this@AiController) }
                state=state.copy(indexing=true)
                val api=apiFor(prefs.key)
                withContext(Dispatchers.IO) {
                    index.sync(approved,api) { p ->
                        scope.launch { if(worker===owner && owner.isActive)state=state.copy(progress=p) }
                    }
                }
                state=state.copy(progress=withContext(Dispatchers.IO){index.progress(approved)})
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                ensureActive()
                configure(prefs.copy(paused=true))
                state=state.copy(error=(e as? AiError)?.safeMessage?:"Indexing paused. Check the recording and available storage.")
            } finally {
                if(worker===owner) {
                    app?.let { IndexService.end(it,this@AiController) }
                    state=state.copy(indexing=false)
                    worker=null
                }
            }
        }
        worker=job;job.start()
    }
    override fun saveKey(key:String) {
        if(!state.ready)return
        val clean=key.trim()
        if(clean.isNotEmpty() && (clean.length !in 12..512 || clean.any { it.code !in 33..126 })) {
            state=state.copy(error="Enter a complete Gemini API key.");return
        }
        halt();stopChat();dismissError()
        configure(prefs.copy(key=clean,enabled=false,paused=prefs.paused||prefs.auto||state.progress.done<state.progress.total))
    }
    override fun enable(value:Boolean) {
        if(!state.ready||prefs.key.isEmpty())return
        dismissError()
        if(!value){ halt();stopChat() }
        configure(prefs.copy(enabled=value,paused=prefs.paused || (!value && (prefs.auto||state.progress.done<state.progress.total))))
    }
    override fun startIndex(firstFive:Boolean) {
        if(!state.enabled||entries.isEmpty()||clearing)return
        halt();stopChat();dismissError()
        val selection=if(firstFive)newest().associate { it.id to it.clips.size } else emptyMap()
        configure(prefs.copy(auto=!firstFive,paused=false,trial=selection))
        state=state.copy(progress=AiProgress())
        refresh()
    }
    override fun pauseIndex() {
        if(!state.ready)return
        halt()
        configure(prefs.copy(paused=true))
    }
    override fun resumeIndex() {
        if(!state.enabled || clearing)return
        dismissError();configure(prefs.copy(paused=false));refresh()
    }
    override fun deleteIndex() {
        if(!state.ready||clearing)return
        halt();stopChat();dismissError();clearing=true
        configure(prefs.copy(auto=false,paused=false,trial=emptyMap()))
        state=state.copy(progress=AiProgress())
        commit {
            try { index.clear() }
            finally { scope.launch { clearing=false } }
        }
    }
    override fun send(question:String) {
        val q=question.trim().take(4000)
        if(q.isBlank()||!state.enabled||state.busy||state.progress.chunks==0)return
        val thread=state.threads.find { it.id==state.selected } ?: AiThread(newId(),q.take(65))
        val api=apiFor(prefs.key)
        val tools=index.tools(selectedAudio(),api)
        state=state.copy(error="",busy=true,live=AiTurn(q))
        val job=scope.launch(start=CoroutineStart.LAZY) {
            val owner=coroutineContext.job
            try {
                val answer=withContext(Dispatchers.IO) {
                    api.chat(q,thread.turns,tools) { partial ->
                        scope.launch { if(chat===owner && owner.isActive)state=state.copy(live=partial) }
                    }
                }
                val next=thread.copy(turns=thread.turns+answer)
                history(listOf(next)+state.threads.filterNot { it.id==thread.id },next.id)
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                ensureActive()
                state=state.copy(error=(e as? AiError)?.safeMessage?:"Couldn’t finish this answer. Please retry.")
            } finally {
                if(chat===owner){ chat=null;state=state.copy(busy=false,live=null) }
            }
        }
        chat=job;job.start()
    }
    override fun stopChat() {
        chat?.cancel();chat=null
        state=state.copy(busy=false,live=null)
    }
    override fun select(id:String) {
        if(state.busy || (id.isNotEmpty() && state.threads.none { it.id==id }))return
        state=state.copy(selected=id,error="")
    }
    override fun rename(id:String,title:String) {
        if(title.isBlank()||state.busy)return
        history(state.threads.map { if(it.id==id)it.copy(title=title.trim().take(100)) else it },state.selected)
    }
    override fun deleteChat(id:String) {
        if(state.busy)return
        history(state.threads.filterNot { it.id==id },if(state.selected==id)"" else state.selected)
    }
    override fun dismissError(){ if(state.ready)state=state.copy(error="") }
}
