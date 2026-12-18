package com.socialflow.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.storage.storage
import com.socialflow.app.data.Sf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun localToUtc(date: LocalDate, time: LocalTime): String =
    LocalDateTime.of(date, time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_INSTANT)

private fun platformWarnings(platforms: Set<String>, caption: String, isVideo: Boolean): List<String> {
    val w = mutableListOf<String>()
    val chars = caption.codePointCount(0, caption.length)
    if ("tiktok" in platforms && chars > 2200) w.add("TikTok: caption max 2200 caratteri.")
    if ("instagram" in platforms && chars > 2200) w.add("Instagram: caption max 2200 caratteri.")
    if ("youtube" in platforms && !isVideo) w.add("YouTube: solo video, niente immagini.")
    if ("facebook" in platforms && chars > 63206) w.add("Facebook: caption max 63206 caratteri.")
    return w
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PublishScreen() {
    val status by Sf.client.auth.sessionStatus.collectAsState()
    val user = (status as? SessionStatus.Authenticated)?.session?.user
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var caption by remember { mutableStateOf("") }
    var selectedAccounts by remember { mutableStateOf(setOf<String>()) }
    var accounts by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var scheduled by remember { mutableStateOf(false) }
    var pickDate by remember { mutableStateOf(LocalDate.now()) }
    var pickTime by remember { mutableStateOf(LocalTime.of(12, 0)) }
    var showDate by remember { mutableStateOf(false) }
    var showTime by remember { mutableStateOf(false) }
    var uri by remember { mutableStateOf<Uri?>(null) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val datePickerState = rememberDatePickerState()
    val timePickerState = rememberTimePickerState()

    LaunchedEffect(user) {
        if (user != null) accounts = Sf.client.from("social_accounts").select { filter { eq("user_id", user.id) } }.decodeList<JsonObject>()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> uri = u }
    val isVideo = uri != null && (ctx.contentResolver.getType(uri!!)?.startsWith("video/") == true)
    val selectedPlatforms = accounts
        .filter { it["id"]!!.jsonPrimitive.content in selectedAccounts }
        .mapNotNull { it["platform"]?.jsonPrimitive?.content }
        .toSet()
    val warnings = platformWarnings(selectedPlatforms, caption, isVideo)

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Pubblica", style = MaterialTheme.typography.headlineMedium)
        if (user == null) { Text("Accedi da Account prima."); return@Column }

        Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }) {
            Text(uri?.lastPathSegment ?: "Scegli video/immagine")
        }
        OutlinedTextField(caption, { caption = it }, label = { Text("Descrizione") }, modifier = Modifier.fillMaxWidth(), minLines = 3)

        Text("Account:")
        accounts.forEach { a ->
            val id = a["id"]!!.jsonPrimitive.content
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = id in selectedAccounts, onCheckedChange = { selectedAccounts = if (id in selectedAccounts) selectedAccounts - id else selectedAccounts + id })
                Text("${a["platform"]?.jsonPrimitive?.contentOrNull}: ${a["username"]?.jsonPrimitive?.contentOrNull}")
            }
        }

        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(checked = scheduled, onCheckedChange = { scheduled = it })
            Button(onClick = { showDate = true }, enabled = scheduled) { Text(pickDate.toString()) }
            Button(onClick = { showTime = true }, enabled = scheduled) { Text(pickTime.toString()) }
        }

        warnings.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }

        Button(enabled = !busy && uri != null && selectedAccounts.isNotEmpty(), onClick = {
            busy = true
            msg = ""
            scope.launch {
                try {
                    val uid = user!!.id
                    val fileName = uri!!.lastPathSegment ?: "media"
                    val path = "$uid/${System.currentTimeMillis()}_$fileName"
                    val bytes = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri!!)?.use { it.readBytes() } ?: ByteArray(0) }
                    Sf.client.storage.get("media").upload(path, bytes)
                    val mime = ctx.contentResolver.getType(uri!!) ?: "video/mp4"
                    val kind = if (mime.startsWith("video/")) "video" else "image"

                    val mf = Sf.client.from("media_files").insert(buildJsonObject {
                        put("user_id", JsonPrimitive(uid)); put("storage_path", JsonPrimitive(path))
                        put("mime_type", JsonPrimitive(mime)); put("kind", JsonPrimitive(kind))
                        put("size_bytes", JsonPrimitive(bytes.size.toLong()))
                    }).decodeSingle<JsonObject>()
                    val mfId = mf["id"]!!.jsonPrimitive.content

                    // Se scheduled, controlla che la data non sia nel passato
                    if (scheduled) {
                        val schedUtc = localToUtc(pickDate, pickTime)
                        if (java.time.Instant.parse(schedUtc).isBefore(java.time.Instant.now())) throw RuntimeException("Data/ora nel passato")
                    }
                    
                    val post = Sf.client.from("posts").insert(buildJsonObject {
                        put("user_id", JsonPrimitive(uid)); put("caption", JsonPrimitive(caption)); put("media_file_id", JsonPrimitive(mfId))
                        put("status", JsonPrimitive(if (scheduled) "scheduled" else "uploading"))
                        if (scheduled) put("scheduled_at", JsonPrimitive(localToUtc(pickDate, pickTime)))
                    }).decodeSingle<JsonObject>()
                    val postId = post["id"]!!.jsonPrimitive.content

                    selectedAccounts.forEach { accId ->
                        val acc = accounts.find { it["id"]!!.jsonPrimitive.content == accId }!!
                        Sf.client.from("post_platforms").insert(buildJsonObject {
                            put("post_id", JsonPrimitive(postId))
                            put("social_account_id", JsonPrimitive(accId))
                            put("platform", JsonPrimitive(acc["platform"]!!.jsonPrimitive.content))
                            put("status", JsonPrimitive(if (scheduled) "scheduled" else "uploading"))
                        })
                    }
                    if (scheduled) {
                        Sf.client.from("scheduled_posts").insert(buildJsonObject {
                            put("post_id", JsonPrimitive(postId)); put("run_at", JsonPrimitive(localToUtc(pickDate, pickTime)))
                        })
                    } else {
                        withContext(Dispatchers.IO) {
                            val jwt = Sf.client.auth.currentAccessTokenOrNull() ?: return@withContext
                            val c = java.net.URI("${Sf.WORKER_URL}?action=enqueue").toURL().openConnection() as java.net.HttpURLConnection
                            c.requestMethod = "POST"
                            c.setRequestProperty("apikey", Sf.SUPABASE_KEY)
                            c.setRequestProperty("Authorization", "Bearer $jwt")
                            c.setRequestProperty("Content-Type", "application/json")
                            c.doOutput = true
                            c.outputStream.use { it.write("""{"post_id":"$postId"}""".toByteArray()) }
                            val code = c.responseCode
                            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: ""
                            if (code >= 400) throw RuntimeException("Worker HTTP $code: $body")
                        }
                    }
                    msg = "Inviato."
                } catch (e: Exception) { msg = e.message ?: "errore" }
                finally { busy = false }
            }
        }) { Text(if (busy) "Pubblicando..." else "Pubblica") }
        Text(msg)
    }

    if (showDate) {
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let {
                        pickDate = java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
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
                    pickTime = LocalTime.of(timePickerState.hour, timePickerState.minute)
                    showTime = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showTime = false }) { Text("Annulla") } }
        )
    }
}