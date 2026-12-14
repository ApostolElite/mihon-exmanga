package eu.kanade.tachiyomi.extension.ru.exmanga

import android.content.Context
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Both private files live in Kuchie's application data. Neither is part of the
 * source preference screen or the settings snapshot exchanged with Flutter.
 * Separating them protects a copy of just one file. This is not iOS Keychain
 * isolation: code with access to the whole runtime directory can read both.
 */
internal class ExSessionStore(app: Context, sourceId: Long) {
    private val keyFile = app.getSharedPreferences("exmanga_key_$sourceId", Context.MODE_PRIVATE)
    private val record = app.getSharedPreferences("exmanga_session_$sourceId", Context.MODE_PRIVATE)
    private val aad = "exmanga.org/$sourceId/v1".toByteArray()

    fun clear() {
        keyFile.edit().remove("key").commit()
        record.edit().remove("sealed").commit()
    }

    fun save(token: String) {
        val random = SecureRandom()
        val key = ByteArray(32).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val sealed = nonce + cipher.doFinal(token.toByteArray())
        val encoder = Base64.getEncoder()
        check(keyFile.edit().putString("key", encoder.encodeToString(key)).commit())
        check(record.edit().putString("sealed", encoder.encodeToString(sealed)).commit())
        check(load() == token)
    }

    fun load(): String? {
        val data = record.getString("sealed", null)
        val secret = keyFile.getString("key", null)
        if (data == null && secret == null) return null
        val decoder = Base64.getDecoder()
        val sealed = decoder.decode(requireNotNull(data))
        val key = decoder.decode(requireNotNull(secret))
        require(sealed.size > 28 && key.size == 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed, 12, sealed.size - 12).toString(Charsets.UTF_8)
    }
}
