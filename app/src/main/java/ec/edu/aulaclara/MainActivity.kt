package ec.edu.aulaclara

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.auth.AuthTabIntent
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ec.edu.aulaclara.data.remote.MOODLE_CALLBACK
import ec.edu.aulaclara.data.remote.MoodleApi
import ec.edu.aulaclara.data.remote.MoodleSessionStore
import ec.edu.aulaclara.di.AulaClaraApplication
import ec.edu.aulaclara.ui.AulaClaraApp
import ec.edu.aulaclara.ui.MoodleViewModel

class MainActivity : ComponentActivity() {
    private val moodle: MoodleViewModel by viewModels {
        viewModelFactory {
            initializer {
                val app = application as AulaClaraApplication
                MoodleViewModel(MoodleApi(BuildConfig.AULA_CLARA_API_URL), MoodleSessionStore(app), app.agendaRepository)
            }
        }
    }

    private val authentication = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_OK) {
            result.resultUri?.toString()?.let(moodle::finish)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        readCallback(intent)
        setContent { AulaClaraApp(moodle, ::startInstitutionalLogin) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readCallback(intent)
    }

    private fun startInstitutionalLogin() = moodle.start { url ->
        val uri = Uri.parse(url)
        check(uri.scheme == "https")
        AuthTabIntent.Builder().build().launch(authentication, uri, MOODLE_CALLBACK)
    }

    private fun readCallback(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW || intent.data?.scheme != MOODLE_CALLBACK) return
        val callback = intent.dataString
        intent.data = null
        callback?.let(moodle::finish)
    }
}
