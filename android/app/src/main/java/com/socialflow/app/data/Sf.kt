package com.socialflow.app.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import com.socialflow.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection

object Sf {
    const val SUPABASE_URL = BuildConfig.SUPABASE_URL
    const val SUPABASE_KEY = BuildConfig.SUPABASE_KEY

    val client: SupabaseClient = createSupabaseClient(
        supabaseUrl = SUPABASE_URL,
        supabaseKey = SUPABASE_KEY
    ) {
        install(Auth)
        install(Postgrest)
        install(Storage)
    }

    const val WORKER_URL = "$SUPABASE_URL/functions/v1/publish-worker"
    const val OAUTH_BASE = "$SUPABASE_URL/functions/v1/publish-worker"

    // Risultato OAuth letto dal deep link, consumato da AccountScreen
    @Volatile var oauthResult: String? = null

    suspend fun callWorker(action: String, body: String? = null, base: String = WORKER_URL): String = withContext(Dispatchers.IO) {
        val jwt = client.auth.currentAccessTokenOrNull() ?: throw RuntimeException("Non loggato")
        val url = if (body == null) "$base?action=$action" else "$base?action=$action"
        val c = java.net.URI(url).toURL().openConnection() as HttpURLConnection
        c.requestMethod = if (body != null) "POST" else "GET"
        c.setRequestProperty("Authorization", "Bearer $jwt")
        c.setRequestProperty("apikey", SUPABASE_KEY)
        if (body != null) {
            c.setRequestProperty("Content-Type", "application/json")
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val resp = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }?.decodeToString() ?: ""
        if (code >= 400) throw RuntimeException("$action HTTP $code: $resp")
        resp
    }
}