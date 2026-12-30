package dev.stoic.journal

import java.nio.CharBuffer

/** Same PBKDF2-HMAC-SHA256 parameters and UTF-8 password as the Android provider. */
internal object NativeUnlock {
    private val loaded = try {
        System.loadLibrary("stoic_unlock")
        true
    } catch (_: UnsatisfiedLinkError) { false }

    private external fun derive(password: ByteArray, salt: ByteArray, key: ByteArray): Boolean

    fun tryKey(password: CharArray, salt: ByteArray): ByteArray? {
        if (!loaded || password.isEmpty()) return null
        val bytes = Charsets.UTF_8.encode(CharBuffer.wrap(password))
        val input = ByteArray(bytes.remaining())
        bytes.get(input)
        if (bytes.hasArray()) bytes.array().fill(0)
        return try {
            val result = ByteArray(32)
            if (derive(input, salt, result)) result else null
        } catch (_: UnsatisfiedLinkError) { null }
        finally { input.fill(0) }
    }
}
