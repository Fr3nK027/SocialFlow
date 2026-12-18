package com.socialflow.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.socialflow.app.data.Sf
import com.socialflow.app.ui.SocialFlowApp
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleOauthIntent(intent)
        setContent { SocialFlowApp() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOauthIntent(intent)
    }

    private fun handleOauthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "socialflow" && data.host == "oauth-done") {
            // OAuth completato: salva il risultato, rilancia MainActivity, consuma l'intent
            val ok = data.getQueryParameter("ok")
            val err = data.getQueryParameter("err")
            Sf.oauthResult = if (ok == "1") "Account collegato con successo." else "OAuth fallito: ${err ?: "errore sconosciuto"}"
            intent.action = Intent.ACTION_MAIN
            intent.data = null
            val restart = Intent(this, MainActivity::class.java)
            restart.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            startActivity(restart)
            finish()
        }
    }
}