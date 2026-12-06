package ec.edu.aulaclara.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Local credentials only. Never persist or log the original password. Call on IO. */
internal object PasswordHash {
    fun salt(): String = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
    fun derive(password: String, salt: String): String {
        val spec = PBEKeySpec(password.toCharArray(), Base64.getDecoder().decode(salt), 210_000, 256)
        return try {
            Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        } finally { spec.clearPassword() }
    }
    fun matches(password: String, salt: String, expected: String): Boolean = salt.isNotEmpty() &&
        MessageDigest.isEqual(derive(password, salt).toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
}
