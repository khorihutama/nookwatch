package id.nookwatch.camera.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import id.nookwatch.camera.core.CameraSession
import id.nookwatch.camera.core.NetworkSettings
import id.nookwatch.camera.core.ThermalConfig
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local storage for the camera token and the BYO-TURN settings.
 *
 * Values are sealed with AES-256-GCM under a key that lives in the Android
 * Keystore and never leaves it. The ciphertext sits in app-private
 * SharedPreferences, which are excluded from backup and device transfer.
 * Nothing here is ever logged.
 */
class SecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nookwatch.secure.v1", Context.MODE_PRIVATE)

    fun session(): CameraSession? = open(KEY_SESSION)?.let { j ->
        runCatching {
            val o = JSONObject(j)
            CameraSession(
                o.getString("server"), o.getString("token"), o.getString("device_id"),
                o.getString("room_id"), o.getString("room_name"), o.getString("device_name"), o.optBoolean("local_host", false),
            )
        }.getOrNull()
    }

    fun saveSession(s: CameraSession) = seal(
        KEY_SESSION,
        JSONObject()
            .put("server", s.server).put("token", s.token).put("device_id", s.deviceId)
            .put("room_id", s.roomId).put("room_name", s.roomName).put("device_name", s.deviceName).put("local_host", s.localHost)
            .toString(),
    )

    fun clearSession() = prefs.edit().remove(KEY_SESSION).apply()

    fun network(): NetworkSettings = open(KEY_NETWORK)?.let { j ->
        runCatching {
            val o = JSONObject(j)
            NetworkSettings(
                o.optBoolean("custom_turn"), o.optString("turn_urls"),
                o.optString("turn_username"), o.optString("turn_credential"),
            )
        }.getOrNull()
    } ?: NetworkSettings()

    fun saveNetwork(n: NetworkSettings) = seal(
        KEY_NETWORK,
        JSONObject()
            .put("custom_turn", n.customTurn).put("turn_urls", n.turnUrls)
            .put("turn_username", n.turnUsername).put("turn_credential", n.turnCredential)
            .toString(),
    )

    /** Reset: removes the BYO-TURN settings from this phone. */
    fun resetNetwork() = prefs.edit().remove(KEY_NETWORK).apply()

    /** Last server URL typed on the setup screen (not secret). */
    var lastServer: String
        get() = prefs.getString(KEY_LAST_SERVER, "") ?: ""
        set(v) = prefs.edit().putString(KEY_LAST_SERVER, v).apply()

    fun thermal(): ThermalConfig {
        val d = ThermalConfig()
        val c = ThermalConfig(
            prefs.getFloat(KEY_THROTTLE, d.throttleAtC.toFloat()).toDouble(),
            prefs.getFloat(KEY_CUTOFF, d.cutoffAtC.toFloat()).toDouble(),
        )
        return if (c.validate() == null) c else d
    }

    fun saveThermal(c: ThermalConfig) = prefs.edit()
        .putFloat(KEY_THROTTLE, c.throttleAtC.toFloat())
        .putFloat(KEY_CUTOFF, c.cutoffAtC.toFloat())
        .apply()

    private fun seal(name: String, plain: String) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val sealed = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    private fun open(name: String): String? {
        val b64 = prefs.getString(name, null) ?: return null
        return try {
            val data = Base64.decode(b64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_BYTES))
            String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Exception) {
            // Key lost (for example after a restore to another phone): drop the value.
            prefs.edit().remove(name).apply()
            null
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "nookwatch.local.v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val KEY_SESSION = "session"
        const val KEY_NETWORK = "network"
        const val KEY_LAST_SERVER = "last_server"
        const val KEY_THROTTLE = "thermal_throttle_c"
        const val KEY_CUTOFF = "thermal_cutoff_c"
    }
}
