package com.socialflow.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.github.jan.supabase.auth.SignOutScope
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import com.socialflow.app.data.Sf
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen() {
    val status by Sf.client.auth.sessionStatus.collectAsState()
    val user = (status as? SessionStatus.Authenticated)?.session?.user
    val scope = rememberCoroutineScope()
    var posts by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var platforms by remember { mutableStateOf<Map<String, List<JsonObject>>>(emptyMap()) }
    var errors by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var cancelError by remember { mutableStateOf<String?>(null) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var retryError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    
    suspend fun loadData() {
        if (user != null) {
            loading = true
            posts = Sf.client.from("posts").select {
                filter { eq("user_id", user.id) }
                order("created_at", Order.DESCENDING)
                limit(50)
            }.decodeList<JsonObject>()
            val ids = posts.map { it["id"]!!.jsonPrimitive.content }
            val pp = if (ids.isEmpty()) emptyList() else Sf.client.from("post_platforms").select {
                filter { isIn("post_id", ids) }
            }.decodeList<JsonObject>()
            platforms = pp.groupBy { it["post_id"]?.jsonPrimitive?.contentOrNull ?: "?" }
            errors = pp.filter { it["error"]?.jsonPrimitive?.contentOrNull != null }
            loading = false
        }
    }
    
    LaunchedEffect(user) {
        loadData()
        while (true) {
            delay(30_000)
            loadData()
        }
    }
    val pullRefreshState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = loading,
        onRefresh = { scope.launch { loadData() } },
        state = pullRefreshState,
        modifier = Modifier.fillMaxSize()
    ) {
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Dashboard", style = MaterialTheme.typography.headlineMedium)
        if (cancelError != null) {
            Text(cancelError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (deleteError != null) {
            Text(deleteError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (retryError != null) {
            Text(retryError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (user == null) {
            Text("Non loggato. Vai su Account per accedere.")
        } else if (loading) {
            Text("Caricamento...", style = MaterialTheme.typography.bodyMedium)
        } else {
            Text("Ultimi post: ${posts.size}")
            platforms.forEach { (platform, pps) ->
                Text("${platform.uppercase()}: ${pps.size}", style = MaterialTheme.typography.labelMedium)
            }
            if (errors.isNotEmpty()) {
                Text("Errori:", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                errors.take(5).forEach { e ->
                    Text("${e["platform"]?.jsonPrimitive?.contentOrNull}: ${e["error"]?.jsonPrimitive?.contentOrNull}", 
                         style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            posts.take(10).forEach { p ->
                val postId = p["id"]?.jsonPrimitive?.contentOrNull
                val postPlatforms = platforms[postId ?: ""] ?: emptyList()
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(p["caption"]?.jsonPrimitive?.contentOrNull?.take(60) ?: "(senza testo)")
                        Text("Stato: ${p["status"]?.jsonPrimitive?.contentOrNull ?: "n/d"}", style = MaterialTheme.typography.labelSmall)
                        postPlatforms.forEach { pp ->
                            val platform = pp["platform"]?.jsonPrimitive?.contentOrNull ?: "?"
                            val status = pp["status"]?.jsonPrimitive?.contentOrNull ?: "?"
                            val error = pp["error"]?.jsonPrimitive?.contentOrNull
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("$platform: $status", style = MaterialTheme.typography.labelSmall)
                                if (error != null && (status == "failed" || status == "requires_action")) {
                                    TextButton(onClick = {
                                        scope.launch {
                                            try {
                                                retryError = null
                                                val ppId = pp["id"]!!.jsonPrimitive.content
                                                Sf.callWorker("retry", """{"pp_id":"$ppId"}""")
                                                loadData()
                                            } catch (e: Exception) { retryError = e.message }
                                        }
                                    }) { Text("Retry", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        val postStatus = p["status"]?.jsonPrimitive?.contentOrNull
                        if (postStatus != "published" && postStatus != "cancelled") {
                            TextButton(onClick = {
                                scope.launch {
                                    try {
                                        cancelError = null
                                        Sf.callWorker("cancel", """{"post_id":"$postId"}""")
                                        loadData()
                                    } catch (e: Exception) { cancelError = e.message }
                                }
                            }) { Text("Annulla", style = MaterialTheme.typography.labelSmall) }
                        }
                        Spacer(Modifier.height(4.dp))
                        if (postStatus != "cancelled") {
                            TextButton(onClick = {
                                scope.launch {
                                    try {
                                        deleteError = null
                                        Sf.callWorker("delete", """{"post_id":"$postId"}""")
                                        loadData()
                                    } catch (e: Exception) { deleteError = e.message }
                                }
                            }) { Text("Elimina", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
fun AccountScreen() {
    val status by Sf.client.auth.sessionStatus.collectAsState()
    val user = (status as? SessionStatus.Authenticated)?.session?.user
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var regMode by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var accounts by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var syncing by remember { mutableStateOf(false) }

    // Leggi il risultato dell'OAuth dal deep link (ok=1|0&err=...)
    LaunchedEffect(Unit) {
        Sf.oauthResult?.let { msg = it; Sf.oauthResult = null }
    }

    suspend fun loadAccounts() {
        if (user != null) accounts = Sf.client.from("social_accounts").select { filter { eq("user_id", user.id) } }.decodeList<JsonObject>()
    }
    LaunchedEffect(user) { loadAccounts() }

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Account", style = MaterialTheme.typography.headlineMedium)
        if (user == null) {
            OutlinedTextField(email, { email = it }, label = { Text("Email") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Button(onClick = {
                scope.launch {
                    try {
                        if (regMode) {
                            Sf.client.auth.signUpWith(Email) { this.email = email; this.password = pass }
                            msg = "Registrato. Controlla la email per confermare."
                        } else {
                            Sf.client.auth.signInWith(Email) { this.email = email; this.password = pass }
                            msg = "Login OK"
                        }
                    } catch (e: Exception) { msg = e.message ?: "errore" }
                }
            }) { Text(if (regMode) "Registrati" else "Accedi") }
            TextButton(onClick = { regMode = !regMode }) { Text(if (regMode) "Hai già un account? Accedi" else "Non hai un account? Registrati") }
            Text(msg)
        } else {
            Text("Loggato: ${user!!.email}")
            Text("Account collegati: ${accounts.size}")
            accounts.forEach { a ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val avatar = a["avatar_url"]?.jsonPrimitive?.contentOrNull
                        if (avatar != null) AsyncImage(model = avatar, contentDescription = null, modifier = Modifier.size(40.dp))
                        Column(Modifier.weight(1f)) {
                            Text("${a["platform"]?.jsonPrimitive?.contentOrNull}: ${a["username"]?.jsonPrimitive?.contentOrNull}")
                            val exp = a["token_expires_at"]?.jsonPrimitive?.contentOrNull
                            val conn = if (exp != null && runCatching { java.time.Instant.parse(exp) }.getOrNull()?.isAfter(java.time.Instant.now()) == true) "Connesso" else "Scade: $exp"
                            Text(conn, style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = {
                            scope.launch {
                                try {
                                    msg = ""
                                    val body = Sf.callWorker("oauth_start&platform=${a["platform"]?.jsonPrimitive?.content}", null, Sf.OAUTH_BASE)
                                    val url = Json.parseToJsonElement(body).jsonObject["url"]!!.jsonPrimitive.content
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                } catch (e: Exception) { msg = "OAuth: ${e.message}" }
                            }
                        }) { Text("Riconnetti") }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("tiktok" to "TikTok", "instagram" to "Instagram", "youtube" to "YouTube", "facebook" to "Facebook").forEach { (p, label) ->
                    OutlinedButton(onClick = {
                        scope.launch {
                            try {
                                msg = ""
                                val body = Sf.callWorker("oauth_start&platform=$p", null, Sf.OAUTH_BASE)
                                val url = Json.parseToJsonElement(body).jsonObject["url"]!!.jsonPrimitive.content
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (e: Exception) { msg = "OAuth: ${e.message}" }
                        }
                    }) { Text(label) }
                }
            }
            Button(onClick = {
                syncing = true
                scope.launch {
                    try {
                        Sf.callWorker("sync", "{}")
                        msg = "Sync OK"
                        loadAccounts()
                    } catch (e: Exception) { msg = "Sync: ${e.message}" }
                    syncing = false
                }
            }, enabled = !syncing) { Text(if (syncing) "Syncing..." else "Sincronizza analytics") }
            Button(onClick = { scope.launch { Sf.client.auth.signOut(SignOutScope.LOCAL) } }) { Text("Esci") }
            Text(msg)
        }
    }
}