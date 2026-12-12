package kr.moduit.meetingapp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 연결 키처럼 새면 안 되는 값을 폰 안 열쇠 보관함(Android Keystore)의 키로 암호화해 둔다.
 * 키 자체는 보관함 밖으로 나오지 않는다. 보관함을 못 쓰면 저장하지 않는다(평문으로 두지 않음).
 */
object Secure {
    private const val ALIAS = "hubit_secret_v1"
    private fun sp(c: Context) = c.getSharedPreferences("secure", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    fun put(c: Context, name: String, value: String): Boolean = try {
        if (value.isEmpty()) { sp(c).edit().remove(name).apply(); true } else {
            val ci = Cipher.getInstance("AES/GCM/NoPadding"); ci.init(Cipher.ENCRYPT_MODE, key())
            val out = ci.iv + ci.doFinal(value.toByteArray(Charsets.UTF_8))
            sp(c).edit().putString(name, Base64.encodeToString(out, Base64.NO_WRAP)).apply(); true
        }
    } catch (_: Exception) { false }

    fun get(c: Context, name: String): String = try {
        val raw = sp(c).getString(name, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        if (raw == null || raw.size < 13) "" else {
            val ci = Cipher.getInstance("AES/GCM/NoPadding")
            ci.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(ci.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        }
    } catch (_: Exception) { "" }
}
