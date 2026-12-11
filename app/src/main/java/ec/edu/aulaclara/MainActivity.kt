package ec.edu.aulaclara

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ec.edu.aulaclara.data.remote.AULA_CLARA_CALLBACK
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
                MoodleViewModel(MoodleApi(BuildConfig.AULA_CLARA_API_URL), MoodleSessionStore(app), app.agendaRepository,
                    app.cacheDir)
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

    private fun startInstitutionalLogin() {
        val service = Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION)
        val browsers = packageManager.queryIntentServices(service, 0).map { it.serviceInfo.packageName }
        val authBrowsers = packageManager.queryIntentServices(service.addCategory(CustomTabsService.CATEGORY_AUTH_TAB), 0)
            .map { it.serviceInfo.packageName }
        val browser = CustomTabsClient.getPackageName(this, authBrowsers, true)
            ?: CustomTabsClient.getPackageName(this, browsers)
        if (browser == null) {
            moodle.browserUnavailable()
            return
        }
        moodle.start { uri ->
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            tab.launch(authentication, uri, MOODLE_CALLBACK)
        }
    }

    private fun readCallback(intent: Intent) {
        val scheme = intent.data?.scheme
        if (intent.action != Intent.ACTION_VIEW || (scheme != MOODLE_CALLBACK && scheme != AULA_CLARA_CALLBACK)) return
        val callback = intent.dataString
        intent.data = null
        callback?.let(moodle::finish)
    }
}
