package dev.stoic.journal

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android owns the biometric templates. Every use of this non-exportable
 * wrapping key requires authentication for this exact cipher operation. */
class Biometric(private val dir: File) {
    private val alias = "stoic.biometric.v1"
    private val wrapped = AtomicFile(File(dir, "fingerprint"))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val enabled get() = wrapped.baseFile.exists()
    fun disable() {
        store().deleteEntry(alias)
        wrapped.delete()
    }
    private fun createKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30)
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        generator.init(spec.build())
        return generator.generateKey()
    }
    private fun remember(cipher: Cipher, vault: Vault) {
        val data = cipher.iv + vault.wrap(cipher)
        val out = wrapped.startWrite()
        try { out.write(data); wrapped.finishWrite(out) }
        catch (e: Exception) { wrapped.failWrite(out); throw e }
    }
    fun prompt(activity: Activity, signal: CancellationSignal, vault: Vault?,
               onSuccess: (ByteArray?) -> Unit, onError: (String) -> Unit) {
        val enrolling = vault != null
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val envelope = if (enrolling) null else wrapped.readFully()
            if (envelope == null) {
                cipher.init(Cipher.ENCRYPT_MODE,createKey())
            } else {
                require(envelope.size == 60)
                val secret = store().getKey(alias,null) as SecretKey
                cipher.init(Cipher.DECRYPT_MODE,secret,GCMParameterSpec(128,envelope,0,12))
            }
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(if(enrolling)"Enable fingerprint unlock" else "Unlock Stoic")
                .setSubtitle(if(enrolling)"Confirm your identity to enable quick unlock." else "Confirm your identity to open your journal.")
                .setNegativeButton(if(enrolling)"Cancel" else "Use password",activity.mainExecutor){_,_->onError("")}
            if(Build.VERSION.SDK_INT>=30)
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            builder.build().authenticate(BiometricPrompt.CryptoObject(cipher), signal, activity.mainExecutor,
                object:BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if(signal.isCanceled || activity.isFinishing || activity.isDestroyed)return
                        try {
                            val approved = requireNotNull(result.cryptoObject?.cipher)
                            check(approved === cipher)
                            if(vault!=null) { remember(approved,vault);onSuccess(null) }
                            else onSuccess(approved.doFinal(envelope!!,12,envelope.size-12))
                        } catch (_:Exception){onError("Use your password and enable fingerprint unlock again.")}
                    }
                    override fun onAuthenticationError(code:Int, msg:CharSequence){
                        if(signal.isCanceled)return
                        onError(if(code==BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                            code==BiometricPrompt.BIOMETRIC_ERROR_CANCELED) "" else msg.toString())
                    }
                })
        } catch (_:Exception){
            onError(if(enrolling)"Set up a fingerprint in Android settings first." else
                "Use your password, then turn fingerprint unlock off and on again.")
        }
    }
}
