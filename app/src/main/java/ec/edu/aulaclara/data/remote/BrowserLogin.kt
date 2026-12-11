package ec.edu.aulaclara.data.remote

import android.net.Uri
import java.security.MessageDigest
import java.util.Base64

internal const val MOODLE_CALLBACK = "moodlemobile"
internal const val AULA_CLARA_CALLBACK = "ec.edu.aulaclara.auth"

internal class BrowserLogin(url: String, passport: String) {
    private val launch = Uri.parse(url)

    init {
        require(launch.scheme == "https" && launch.host != null && launch.userInfo == null &&
            launch.fragment == null && launch.encodedPath?.endsWith(MOBILE_LAUNCH_PATH) == true &&
            launch.getQueryParameter("passport") == passport)
    }

    // Moodle binds the redirect to the site and the challenge sent when opening the browser.
    val challenge = MoodleLoginChallenge(passport,
        MessageDigest.getInstance("MD5")
            .digest((url.substringBefore('?').removeSuffix(MOBILE_LAUNCH_PATH) + passport).toByteArray())
            .joinToString("") { "%02x".format(it) })

    val url: Uri = launch.buildUpon().clearQuery().apply {
        for (name in launch.queryParameterNames - "urlscheme") {
            for (value in launch.getQueryParameters(name)) appendQueryParameter(name, value)
        }
        appendQueryParameter("urlscheme", MOODLE_CALLBACK)
    }.build()

    private companion object {
        const val MOBILE_LAUNCH_PATH = "/admin/tool/mobile/launch.php"
    }
}

internal data class MoodleLoginChallenge(val passport: String, val digest: String) {
    fun resultFor(uri: String): String? {
        val scheme = uri.substringBefore(':')
        if (scheme != MOODLE_CALLBACK && scheme != AULA_CLARA_CALLBACK) return null
        val prefix = "$scheme://token="
        if (!uri.startsWith(prefix) || uri.length > prefix.length + 1536) return null
        val result = Uri.decode(uri.removePrefix(prefix))
        if (result.length !in 1..512) return null
        val payload = try {
            String(Base64.getDecoder().decode(result), Charsets.US_ASCII)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return result.takeIf { payload.startsWith("$digest:::") }
    }
}
