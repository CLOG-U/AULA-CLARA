package ec.edu.aulaclara.data.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import ec.edu.aulaclara.data.InstitutionalProfile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal data class AcademicPreferences(val studies: String, val typicalWork: String) {
    fun toJson(): JSONObject = JSONObject().put("studies", studies).put("typical_work", typicalWork)
}

internal class MoodleSessionStore(context: Context) {
    private val preferences = context.getSharedPreferences("aula-clara-moodle", Context.MODE_PRIVATE)
    private val alias = "aulaclara-moodle-session"
    private val profiles = context.getSharedPreferences("aula-clara-perfil-academico", Context.MODE_PRIVATE)

    fun academicProfile(account: String): AcademicPreferences? =
        profiles.getString(account, null)?.let { raw ->
            runCatching {
                val data = JSONObject(raw)
                AcademicPreferences(data.getString("studies"), data.getString("typical_work"))
            }.getOrNull()
        }

    fun saveAcademicProfile(account: String, profile: AcademicPreferences) {
        profiles.edit().putString(account, profile.toJson().toString()).apply()
    }

    // Persists the one-use challenge across leaving and re-entering the app in the browser.
    var pendingLogin: MoodleLoginChallenge?
        get() {
            val passport = preferences.getString("passport", null) ?: return null
            val digest = preferences.getString("passport_digest", null) ?: return null
            return MoodleLoginChallenge(passport, digest)
        }
        set(value) {
            preferences.edit().putString("passport", value?.passport)
                .putString("passport_digest", value?.digest).apply()
        }

    fun save(login: MoodleLogin) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = JSONObject().put("account", login.profile.id).put("name", login.profile.name)
            .put("login", login.profile.login).put("email", login.profile.email)
            .put("token", login.token).put("moodle", login.moodleToken).toString()
        val encrypted = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        preferences.edit().putString("session", encode(cipher.iv) + "." + encode(encrypted)).apply()
    }

    fun get(accountId: String?): MoodleLogin? {
        if (accountId == null) return null
        val stored = preferences.getString("session", null) ?: return null
        return try {
            val (nonce, encrypted) = stored.split('.', limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(nonce, Base64.NO_WRAP)))
            val data = JSONObject(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)).toString(Charsets.UTF_8))
            val profile = InstitutionalProfile(data.getString("account"), data.getString("name"),
                data.getString("login"), if (data.isNull("email")) null else data.getString("email"))
            if (profile.id == accountId) MoodleLogin(profile, data.getString("token"), data.getString("moodle")) else null
        } catch (_: Exception) {
            null
        }
    }

    fun clear() {
        preferences.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
