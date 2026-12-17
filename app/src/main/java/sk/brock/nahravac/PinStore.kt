package sk.brock.nahravac

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * PIN na nočné odomknutie. Zadáva ho majiteľ v appke (raz). Šifruje sa kľúčom AES/GCM z AndroidKeyStore,
 * v súkromných prefs je len šifrovaný text a IV (allowBackup = false). Kľúč zámerne NEvyžaduje overenie
 * používateľa ani odomknuté zariadenie (setUnlockedDeviceRequired), lebo PIN treba prečítať práve pri zamknutom telefóne.
 *
 * PIN sa nikdy nepíše do logov, diagnostiky, runLogu, toastov, výnimiek, karty ani do intentu. Kto volá [load],
 * musí po použití pole vynulovať ([wipe]).
 */
object PinStore {
    private const val ALIAS = "nahravac_pin_key"
    private const val PREFS = "nahravac_pin"
    private const val KEY_CT = "ct"
    private const val KEY_IV = "iv"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEYSTORE = "AndroidKeyStore"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun has(ctx: Context): Boolean = prefs(ctx).contains(KEY_CT)

    /** Zašifruje a uloží [pin]. Pole [pin] nemení (vynuluje ho volajúci). */
    fun save(ctx: Context, pin: CharArray) {
        val bytes = toBytes(pin)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
            val ct = cipher.doFinal(bytes)
            prefs(ctx).edit()
                .putString(KEY_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .apply()
        } finally {
            bytes.fill(0)
        }
    }

    /** Dešifrovaný PIN alebo null (nie je uložený / kľúč chýba). Volajúci ho po použití vynuluje ([wipe]). */
    fun load(ctx: Context): CharArray? {
        val p = prefs(ctx)
        val ct = p.getString(KEY_CT, null) ?: return null
        val iv = p.getString(KEY_IV, null) ?: return null
        val key = key(create = false) ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        val bytes = cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP))
        try {
            return toChars(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Zmaže šifrovaný PIN aj kľúč. */
    fun clear(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        try {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        } catch (e: Exception) {
            // kľúč už nie je
        }
    }

    fun wipe(chars: CharArray?) {
        chars?.fill('\u0000')
    }

    private fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun toBytes(chars: CharArray): ByteArray {
        val buf: ByteBuffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(chars))
        val out = ByteArray(buf.remaining())
        buf.get(out)
        if (buf.hasArray()) buf.array().fill(0)
        return out
    }

    private fun toChars(bytes: ByteArray): CharArray {
        val buf: CharBuffer = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        val out = CharArray(buf.remaining())
        buf.get(out)
        if (buf.hasArray()) buf.array().fill('\u0000')
        return out
    }
}
