package ec.edu.aulaclara

import android.net.Uri
import ec.edu.aulaclara.data.remote.AULA_CLARA_CALLBACK
import ec.edu.aulaclara.data.remote.BrowserLogin
import ec.edu.aulaclara.data.remote.MOODLE_CALLBACK
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MoodleBrowserLoginTest {
    private val site = "https://moodle.example.com/campus"
    private val passport = "A".repeat(43)
    private val digest = "abcdef0123456789".repeat(2)
    private val login = BrowserLogin(
        "$site/admin/tool/mobile/launch.php?service=moodle_mobile_app&passport=$passport" +
            "&urlscheme=$AULA_CLARA_CALLBACK&oauthsso=1",
        passport, digest,
    )

    @Test fun openingMoodleRequestsTheOfficialCallbackAndPreservesTheLoginChallenge() {
        assertEquals(MOODLE_CALLBACK, login.url.getQueryParameter("urlscheme"))
        assertEquals(passport, login.url.getQueryParameter("passport"))
        assertEquals("moodle_mobile_app", login.url.getQueryParameter("service"))
        assertEquals("1", login.url.getQueryParameter("oauthsso"))
    }

    @Test fun onlyCallbacksForThePendingLoginAreAccepted() {
        val result = response(digest)
        assertEquals(result, login.challenge.resultFor("$MOODLE_CALLBACK://token=${Uri.encode(result)}"))
        assertEquals(result, login.challenge.resultFor("$AULA_CLARA_CALLBACK://token=$result"))
        assertNull(login.challenge.resultFor("$MOODLE_CALLBACK://token=${response("0".repeat(32))}"))
        assertNull(login.challenge.resultFor("$MOODLE_CALLBACK://token=%%%"))
        assertNull(login.challenge.resultFor("https://moodle.example.com/?token=$result"))
    }

    private fun response(digest: String): String =
        Base64.getEncoder().encodeToString(("$digest:::" + "C".repeat(32)).toByteArray())
}
