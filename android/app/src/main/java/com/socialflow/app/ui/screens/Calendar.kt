package com.socialflow.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import com.socialflow.app.data.Sf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun localToUtc(date: LocalDate, time: LocalTime): String =
    LocalDateTime.of(date, time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_INSTANT)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarScreen() {
    val status by Sf.client.auth.sessionStatus.collectAsState()
    val user = (status as? SessionStatus.Authenticated)?.session?.user
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var editing by remember { mutableStateOf<JsonObject?>(null) }
    var editDate by remember { mutableStateOf(LocalDate.now()) }
    var editTime by remember { mutableStateOf(LocalTime.of(12, 0)) }
    var editError by remember { mutableStateOf<String?>(null) }
    var showDate by remember { mutableStateOf(false) }
    var showTime by remember { mutableStateOf(false) }
    val datePickerState = rememberDatePickerState()
    val timePickerState = rememberTimePickerState()

    suspend fun reload() {
        if (user == null) return
        items = Sf.client.from("scheduled_posts")
            .select(Columns.raw("*, posts!inner(id, caption, status, user_id)")) {
                filter { eq("posts.user_id", user.id) }
                order("run_at", Order.ASCENDING)
            }
            .decodeList<JsonObject>()
    }

    LaunchedEffect(user) { if (user != null) reload() }

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Calendario", style = MaterialTheme.typography.headlineMedium)
        if (user == null) { Text("Accedi da Account."); return@Column }
        if (items.isEmpty()) Text("Nessun post programmato.")
        items.forEach { sp ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Quando: ${sp["run_at"]?.jsonPrimitive?.contentOrNull ?: "?"}")
                    val post = sp["posts"]?.jsonObject
                    Text(post?.get("caption")?.jsonPrimitive?.contentOrNull?.take(80) ?: "(senza testo)", style = MaterialTheme.typography.bodyMedium)
                    Text("Stato: ${post?.get("status")?.jsonPrimitive?.contentOrNull ?: "?"}", style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconButton(onClick = {
                            editing = sp
                            val runAt = sp["run_at"]?.jsonPrimitive?.contentOrNull
                            if (runAt != null) {
                                val zdt = java.time.ZonedDateTime.parse(runAt).withZoneSameInstant(ZoneId.systemDefault())
                                editDate = zdt.toLocalDate()
                                editTime = zdt.toLocalTime()
                            } else {
                                editDate = LocalDate.now()
                                editTime = LocalTime.of(12, 0)
                            }
                        }) { Icon(Icons.Default.Edit, "Modifica") }
                        IconButton(onClick = {
                            scope.launch {
                                val jwt = Sf.client.auth.currentAccessTokenOrNull() ?: return@launch
                                val c = java.net.URI("${Sf.WORKER_URL}?action=delete").toURL().openConnection() as java.net.HttpURLConnection
                                c.requestMethod = "POST"
                                c.setRequestProperty("Authorization", "Bearer $jwt")
                                c.setRequestProperty("apikey", Sf.SUPABASE_KEY)
                                c.setRequestProperty("Content-Type", "application/json")
                                c.doOutput = true
                                c.outputStream.use { it.write("""{"post_id":"${sp["post_id"]!!.jsonPrimitive.content}"}""".toByteArray()) }
                                val code = c.responseCode
                                val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }?.decodeToString() ?: ""
                                if (code >= 400) throw RuntimeException("Delete HTTP $code: $body")
                                reload()
                            }
                        }) { Icon(Icons.Default.Delete, "Elimina") }
                    }
                }
            }
        }
    }

    if (editing != null) {
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Cambia data/ora") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showDate = true }) { Text(editDate.toString()) }
                    Button(onClick = { showTime = true }) { Text(editTime.toString()) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        val postId = editing!!["post_id"]!!.jsonPrimitive.content
                        val newRunAt = localToUtc(editDate, editTime)
                        
                        // Validazione: data non nel passato
                        if (java.time.Instant.parse(newRunAt).isBefore(java.time.Instant.now())) {
                            editError = "La data è nel passato: scegline una futura."
                            return@launch
                        }
                        
                        // Aggiorna scheduled_posts e resetta queued
                        Sf.client.from("scheduled_posts").update(buildJsonObject {
                            put("run_at", JsonPrimitive(newRunAt))
                            put("queued", JsonPrimitive(false))
                        }) { filter { eq("post_id", postId) } }
                        
                        // Aggiorna posts.scheduled_at
                        Sf.client.from("posts").update(buildJsonObject {
                            put("scheduled_at", JsonPrimitive(newRunAt))
                        }) { filter { eq("id", postId) } }
                        
                        editing = null
                        reload()
                    }
                }) { Text("Salva") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Annulla") } }
        )
    }
    if (editError != null) {
        AlertDialog(
            onDismissRequest = { editError = null },
            title = { Text("Data non valida") },
            text = { Text(editError!!) },
            confirmButton = { TextButton(onClick = { editError = null }) { Text("Ok") } }
        )
    }
    if (showDate) {
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let {
                        editDate = java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
                    }
                    showDate = false
                }) { Text("OK") }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }
    if (showTime) {
        AlertDialog(
            onDismissRequest = { showTime = false },
            title = { Text("Ora") },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                TextButton(onClick = {
                    editTime = LocalTime.of(timePickerState.hour, timePickerState.minute)
                    showTime = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showTime = false }) { Text("Annulla") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnalyticsScreen() {
    val status by Sf.client.auth.sessionStatus.collectAsState()
    val user = (status as? SessionStatus.Authenticated)?.session?.user
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var period by remember { mutableStateOf("day") }
    var syncing by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }

    suspend fun load() {
        if (user == null) return
        val days = when (period) { "week" -> 7; "month" -> 30; else -> 1 }
        val cutoff = LocalDate.now().minusDays((days - 1).toLong()).toString()
        rows = Sf.client.from("analytics")
            .select(Columns.raw("*, social_accounts!inner(platform, user_id)")) {
                filter {
                    eq("social_accounts.user_id", user.id)
                    gte("day", cutoff)
                }
                order("day", Order.DESCENDING)
            }
            .decodeList<JsonObject>()
    }

    LaunchedEffect(user, period) { load() }

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Analytics", style = MaterialTheme.typography.headlineMedium)
        if (user == null) { Text("Accedi da Account."); return@Column }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("day" to "Giorno", "week" to "Settimana", "month" to "Mese").forEach { (p, label) ->
                FilterChip(selected = period == p, onClick = { period = p }, label = { Text(label) })
            }
        }

        Button(onClick = {
            syncing = true
            scope.launch {
                try {
                    val jwt = Sf.client.auth.currentAccessTokenOrNull() ?: return@launch
                    msg = ""
                    val c = java.net.URI("${Sf.WORKER_URL}?action=sync").toURL().openConnection() as java.net.HttpURLConnection
                    c.requestMethod = "POST"
                    c.setRequestProperty("Authorization", "Bearer $jwt")
                    c.setRequestProperty("apikey", Sf.SUPABASE_KEY)
                    c.setRequestProperty("Content-Type", "application/json")
                    c.doOutput = true
                    c.outputStream.use { it.write("{}".toByteArray()) }
                    val code = c.responseCode
                    val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }?.decodeToString() ?: ""
                    if (code >= 400) throw RuntimeException("Sync HTTP $code: $body")
                    msg = "Sync OK"
                    load()
                } catch (e: Exception) { msg = "Sync: ${e.message}" }
                syncing = false
            }
        }, enabled = !syncing) { Text(if (syncing) "Syncing..." else "Sincronizza") }

        Text(msg)
        if (rows.isEmpty()) Text("Nessun dato. Collega un account e premi Sincronizza.")
        rows.forEach { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    val acc = r["social_accounts"]?.jsonObject
                    Text("${acc?.get("platform")?.jsonPrimitive?.contentOrNull ?: "?"} — ${r["day"]?.jsonPrimitive?.contentOrNull ?: "?"}")
                    Text("Follower: ${r["followers"]?.jsonPrimitive?.contentOrNull ?: "n/d"}  View: ${r["views"]?.jsonPrimitive?.contentOrNull ?: "n/d"}  Like: ${r["likes"]?.jsonPrimitive?.contentOrNull ?: "n/d"}", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        if (rows.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Follower nel tempo", style = MaterialTheme.typography.titleSmall)
            val primaryColor = MaterialTheme.colorScheme.primary
            Canvas(Modifier.fillMaxWidth().height(120.dp)) {
                val values = rows.reversed().mapNotNull { it["followers"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() }
                if (values.size >= 2) {
                    val max = values.max().toFloat()
                    val min = values.min().toFloat()
                    val range = (max - min).coerceAtLeast(1f)
                    val stepX = size.width / (values.size - 1).toFloat()
                    val path = androidx.compose.ui.graphics.Path()
                    values.forEachIndexed { i, v ->
                        val x = i * stepX
                        val y = size.height * (1f - (v - min) / range)
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    drawPath(path, color = primaryColor)
                }
            }
        }
    }
}