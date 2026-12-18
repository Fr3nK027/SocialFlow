package com.socialflow.app.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import com.socialflow.app.BuildConfig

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
}