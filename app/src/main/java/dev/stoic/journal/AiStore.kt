package dev.stoic.journal

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import kotlinx.coroutines.Dispatchers

internal data class AiPrefs(
    val key:String="", val enabled:Boolean=false, val auto:Boolean=false,
    val paused:Boolean=false, val trial:Map<String,Int> = emptyMap()
)

// No serialised API responses, model signatures, PCM, file handles or plaintext temp files.
// One ordered lane for disk commits, including a lock followed by an immediate unlock.
internal class AiStore(private val vault:Vault) {
    companion object { val lane = Dispatchers.IO.limitedParallelism(1) }

    private fun <T> read(name:String, empty:T, block:DataInputStream.()->T):T {
        val file = File(vault.dir,name)
        if(!file.exists()) return empty
        val plain=vault.aiOpen(name,file.readBytes())
        return try { DataInputStream(plain.inputStream()).use { it.block() } }
        finally { plain.fill(0) }
    }
    private fun write(name:String, block:DataOutputStream.()->Unit) {
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).use { it.block() }
        val plain=buffer.toByteArray()
        val sealed=try { vault.aiSeal(name,plain) } finally { plain.fill(0) }
        val tmp=File(vault.dir,"$name.new")
        FileOutputStream(tmp).use { it.write(sealed); it.fd.sync() }
        Files.move(tmp.toPath(),File(vault.dir,name).toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
    }
    fun settings()=read("ai-settings.1",AiPrefs()) {
        AiPrefs(readUTF(),readBoolean(),readBoolean(),readBoolean(),
            List(readInt()) { readUTF() to readInt() }.toMap())
    }
    fun save(p:AiPrefs)=write("ai-settings.1") {
        writeUTF(p.key); writeBoolean(p.enabled); writeBoolean(p.auto); writeBoolean(p.paused)
        writeInt(p.trial.size)
        p.trial.forEach { (key,count) -> writeUTF(key); writeInt(count) }
    }
    private fun DataOutputStream.text(value:String) {
        val bytes=value.toByteArray()
        writeInt(bytes.size); write(bytes)
    }
    private fun DataInputStream.text():String {
        val size=readInt()
        require(size in 0..available())
        return String(ByteArray(size).also { readFully(it) }, Charsets.UTF_8)
    }
    fun history():List<AiThread> = read("ai-chats.1",emptyList()) {
        List(readInt()) {
            AiThread(readUTF(),text(),List(readInt()) {
                AiTurn(text(),text(),List(readInt()) { AiStep(text(),text(),readBoolean()) },
                    List(readInt()) {
                        AiHit(readUTF(),text(),readLong(),readLong(),readLong(),readLong(),readLong(),readFloat(),readLong())
                    })
            })
        }
    }
    fun saveHistory(threads:List<AiThread>)=write("ai-chats.1") {
        writeInt(threads.size)
        threads.forEach { thread ->
            writeUTF(thread.id); text(thread.title); writeInt(thread.turns.size)
            thread.turns.forEach { turn ->
                text(turn.question); text(turn.answer); writeInt(turn.steps.size)
                for(step in turn.steps) { text(step.label); text(step.detail); writeBoolean(step.thinking) }
                writeInt(turn.sources.size)
                for(h in turn.sources) {
                    writeUTF(h.entryId); text(h.title); writeLong(h.startMs); writeLong(h.endMs)
                    writeLong(h.durationMs); writeLong(h.added); writeLong(h.embedded)
                    writeFloat(h.score); writeLong(h.indexedUntilMs)
                }
            }
        }
    }
}
