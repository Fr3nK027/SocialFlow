//! SocialFlow worker — processa la coda pgmq e pubblica su TikTok/YouTube/Instagram/Facebook.
//! Alternativa alla cron dell'Edge Function: gira in locale, legge la coda via PostgREST (RPC esposte in pgmq_public).
//! Avvio: SF_SUPABASE_URL=https://xxx.supabase.co SF_SERVICE_KEY=eyJ... cargo run -p sf-worker

use serde::Deserialize;
use std::time::Duration;

const QUEUE: &str = "socialflow";

#[derive(Deserialize)]
struct QueueMsg {
    msg_id: i64,
    message: MsgBody,
}
#[derive(Deserialize)]
struct MsgBody {
    post_id: String,
}
#[derive(Deserialize)]
struct PostRow {
    caption: String,
    media_file_id: Option<String>,
}
#[derive(Deserialize)]
struct PlatformRow {
    id: String,
    social_account_id: String,
    platform: String,
    attempts: i32,
    status: String,
}
#[derive(Deserialize)]
#[allow(dead_code)]
struct AccountRow {
    id: String,
    platform: String,
    external_id: String,
    access_token: String,
    refresh_token: Option<String>,
    token_expires_at: Option<String>,
}
#[derive(Deserialize)]
#[allow(dead_code)]
struct MediaRow {
    id: String,
    storage_path: String,
    mime_type: String,
    kind: String,
    size_bytes: i64,
}

/// Backoff del retry in secondi: 60, 300, 900. Oltre 3 tentativi: 900.
fn retry_delay(attempts: i32) -> u64 {
    [60u64, 300, 900][attempts.min(2) as usize]
}

/// Stato da impostare dopo un fallimento: "requires_action" se token scaduto,
/// "failed" dopo 3 tentativi, "scheduled" per riprova.
fn fail_status(attempts: i32, err: &str) -> &'static str {
    if err.contains("requires_action") || err.contains("invalid_token") || err.contains("token_expired") {
        "requires_action"
    } else if attempts >= 3 {
        "failed"
    } else {
        "scheduled"
    }
}

/// ISO 8601 now (UTC), formato 2026-12-18T14:32:00Z
fn chrono_like_now() -> String {
    let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs();
    let s = t % 60; let mn = (t / 60) % 60; let h = (t / 3600) % 24;
    let days = t / 86400;
    // conversione giorni→data (algoritmo di Howard Hinnant)
    let z = days + 719468;
    let era = z / 146097;
    let doe = z - era * 146097;
    let yoe = (doe - doe/1460 + doe/36524 - doe/146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365*yoe + yoe/4 - yoe/100);
    let mp = (5*doy + 2)/153;
    let d = doy - (153*mp+2)/5 + 1;
    let m = if mp < 10 { mp+3 } else { mp-9 };
    format!("{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z", y, m, d, h, mn, s)
}

/// ISO 8601 now + offset_seconds
fn chrono_like_now_offset(offset_secs: i64) -> String {
    let t = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64 + offset_secs;
    let s = t % 60; let mn = (t / 60) % 60; let h = (t / 3600) % 24;
    let days = t / 86400;
    let z = days + 719468;
    let era = z / 146097;
    let doe = z - era * 146097;
    let yoe = (doe - doe/1460 + doe/36524 - doe/146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365*yoe + yoe/4 - yoe/100);
    let mp = (5*doy + 2)/153;
    let d = doy - (153*mp+2)/5 + 1;
    let m = if mp < 10 { mp+3 } else { mp-9 };
    format!("{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z", y, m, d, h, mn, s)
}

/// Refresh OAuth token per piattaforma. Ritorna JSON con access_token, refresh_token, expires_in.
async fn refresh_token(client: reqwest::Client, platform: &str, refresh: &str) -> Result<serde_json::Value, String> {
    let url = match platform {
        "tiktok" => "https://open.tiktokapis.com/v2/oauth/token/",
        "youtube" | "google" => "https://oauth2.googleapis.com/token",
        "facebook" | "instagram" => "https://graph.facebook.com/v21.0/oauth/access_token",
        _ => return Err(format!("platform {} no refresh", platform)),
    };
    
    let client_id = std::env::var(format!("{}_CLIENT_ID", platform.to_uppercase())).unwrap_or_default();
    let client_secret = std::env::var(format!("{}_CLIENT_SECRET", platform.to_uppercase())).unwrap_or_default();
    
    let body = if platform == "tiktok" {
        serde_json::json!({
            "client_key": client_id,
            "client_secret": client_secret,
            "grant_type": "refresh_token",
            "refresh_token": refresh
        })
    } else if platform == "youtube" || platform == "google" {
        serde_json::json!({
            "client_id": client_id,
            "client_secret": client_secret,
            "grant_type": "refresh_token",
            "refresh_token": refresh
        })
    } else {
        serde_json::json!({
            "client_id": client_id,
            "client_secret": client_secret,
            "grant_type": "fb_exchange_token",
            "fb_exchange_token": refresh
        })
    };
    
    let r = client.post(url)
        .json(&body)
        .send().await.map_err(|e| e.to_string())?;
    
    let tok: serde_json::Value = r.json().await.map_err(|e| e.to_string())?;
    if tok["access_token"].as_str().is_none() {
        return Err(format!("refresh failed: {}", tok));
    }
    Ok(tok)
}

/// Ritorna il token da usare, refreshando se in scadenza o se token_expires_at è null. Patcha social_accounts se refresh.
async fn fresh_token(client: reqwest::Client, base: &str, key: &str, acc: &mut AccountRow) -> Result<String, String> {
    let now = chrono_like_now();
    let expired = match &acc.token_expires_at {
        Some(exp) => exp < &now,
        None => true, // se null, refresha sempre
    };
    if expired {
        if let Some(refresh) = &acc.refresh_token {
            let tok = refresh_token(client.clone(), &acc.platform, refresh).await?;
            acc.access_token = tok["access_token"].as_str().unwrap_or(&acc.access_token).to_string();
            if let Some(new_exp) = tok["expires_in"].as_i64() {
                let new_exp_time = chrono_like_now_offset(new_exp);
                let _ = client
                    .patch(format!("{}/rest/v1/social_accounts?id=eq.{}", base, acc.id))
                    .header("apikey", key)
                    .json(&serde_json::json!({ "access_token": acc.access_token, "token_expires_at": new_exp_time }))
                    .bearer_auth(key).send().await;
            }
        }
    }
    Ok(acc.access_token.clone())
}

/// Helper RPC Supabase: POST su /rest/v1/rpc/<fn> con Content-Profile pgmq_public e apikey.
async fn rpc(client: &reqwest::Client, base: &str, key: &str, fn_name: &str, body: serde_json::Value) -> Result<serde_json::Value, String> {
    let resp = client
        .post(format!("{}/rest/v1/rpc/{}", base, fn_name))
        .header("Content-Profile", "pgmq_public")
        .header("apikey", key)
        .bearer_auth(key)
        .json(&body)
        .send().await.map_err(|e| e.to_string())?
        .error_for_status().map_err(|e| e.to_string())?;
    resp.json().await.map_err(|e| e.to_string())
}

/// Requeue del messaggio in coda per riprova.
async fn requeue(client: reqwest::Client, base: &str, key: &str, post_id: &str, delay_secs: u64) -> Result<(), String> {
    rpc(&client, base, key, "send", serde_json::json!({
        "queue_name": QUEUE, "message": { "post_id": post_id }, "sleep_seconds": delay_secs
    })).await?;
    Ok(())
}

/// Marca il post_platform come failed/requires_action e logga. Incrementa attempts.
async fn fail_platform(client: reqwest::Client, base: &str, key: &str, pp_id: &str, err: &str, status: &str, attempts: i32) -> Result<(), String> {
    client
        .patch(format!("{}/rest/v1/post_platforms?id=eq.{}", base, pp_id))
        .header("apikey", key)
        .json(&serde_json::json!({ "status": status, "error": err, "attempts": attempts }))
        .bearer_auth(key).send().await.map_err(|e| e.to_string())?
        .error_for_status().map_err(|e| e.to_string())?;
    
    client
        .post(format!("{}/rest/v1/publication_logs", base))
        .header("apikey", key)
        .json(&serde_json::json!({
            "post_platform_id": pp_id, "level": "error", "message": format!("tentativo {}: {}", attempts, err)
        }))
        .bearer_auth(key).send().await.map_err(|e| e.to_string())?
        .error_for_status().map_err(|e| e.to_string())?;
    Ok(())
}

/// Stampa help e esce.
fn print_help_and_exit() -> ! {
    eprintln!("SocialFlow worker — processa la coda pgmq e pubblica su TikTok/YouTube/Instagram/Facebook.

Uso:
  sf-worker

Variabili d'ambiente richieste:
  SF_SUPABASE_URL      URL del progetto Supabase (es. https://xxx.supabase.co)
  SF_SERVICE_KEY       Chiave service_role di Supabase

Variabili d'ambiente opzionali (per OAuth refresh):
  TIKTOK_CLIENT_ID     Client key TikTok
  TIKTOK_CLIENT_SECRET Client secret TikTok
  YOUTUBE_CLIENT_ID    Client ID Google
  YOUTUBE_CLIENT_SECRET Client secret Google
  GOOGLE_CLIENT_ID     Alias di YOUTUBE_CLIENT_ID
  GOOGLE_CLIENT_SECRET Alias di YOUTUBE_CLIENT_SECRET
  META_APP_ID          App ID Facebook/Meta
  META_APP_SECRET      App secret Facebook/Meta

Avvio rapido:
  SF_SUPABASE_URL=https://xxx.supabase.co SF_SERVICE_KEY=eyJ... cargo run -p sf-worker");
    std::process::exit(0);
}

#[tokio::main]
async fn main() -> Result<(), String> {
    // --help: stampa usage e esce
    if std::env::args().any(|a| a == "--help" || a == "-h") {
        print_help_and_exit();
    }

    let base = std::env::var("SF_SUPABASE_URL")
        .map_err(|_| "SF_SUPABASE_URL mancante. Usa --help per vedere le variabili richieste.".to_string())?;
    let key = std::env::var("SF_SERVICE_KEY")
        .map_err(|_| "SF_SERVICE_KEY mancante. Usa --help per vedere le variabili richieste.".to_string())?;
    let client = reqwest::Client::new();
    
    println!("SocialFlow worker avviato. Coda: {}", QUEUE);
    
    loop {
        // Leggia un messaggio dalla coda via RPC (POST, sleep_seconds = visibility timeout)
        let raw: serde_json::Value = rpc(&client, &base, &key, "read", serde_json::json!({
            "queue_name": QUEUE, "sleep_seconds": 30, "n": 1
        })).await?;
        let msgs: Vec<QueueMsg> = serde_json::from_value(raw).map_err(|e| e.to_string())?;
        
        if msgs.is_empty() {
            tokio::time::sleep(Duration::from_secs(5)).await;
            continue;
        }
        
        let msg = &msgs[0];
        let post_id = &msg.message.post_id;
        
        println!("Processing post {}", post_id);
        
        // Fetch post
        let posts: Vec<PostRow> = client
            .get(format!("{}/rest/v1/posts", base))
            .header("apikey", &key)
            .query(&[("id", format!("eq.{}", post_id)), ("select", "caption,media_file_id".into())])
            .bearer_auth(&key)
            .send().await.map_err(|e| e.to_string())?
            .error_for_status().map_err(|e| e.to_string())?
            .json().await.map_err(|e| e.to_string())?;
        let post = posts.into_iter().next().ok_or("post non trovato")?;
        
        // Fetch media se presente
        let (file, mv) = if let Some(file_id) = &post.media_file_id {
            let medias: Vec<MediaRow> = client
                .get(format!("{}/rest/v1/media_files", base))
                .header("apikey", &key)
                .query(&[("id", format!("eq.{}", file_id)), ("select", "id,storage_path,mime_type,kind,size_bytes".into())])
                .bearer_auth(&key)
                .send().await.map_err(|e| e.to_string())?
                .error_for_status().map_err(|e| e.to_string())?
                .json().await.map_err(|e| e.to_string())?;
            let mv = medias.into_iter().next().ok_or("media non trovato")?;
            
            let url = format!("{}/storage/v1/object/{}", base, mv.storage_path);
            let file = client.get(&url).header("apikey", &key).bearer_auth(&key).send().await.map_err(|e| e.to_string())?
                .error_for_status().map_err(|e| e.to_string())?
                .bytes().await.map_err(|e| e.to_string())?.to_vec();
            (file, mv)
        } else {
            (vec![], MediaRow { id: String::new(), storage_path: String::new(), mime_type: String::new(), kind: String::new(), size_bytes: 0 })
        };
        
        // Fetch post_platforms
        let pls: Vec<PlatformRow> = client
            .get(format!("{}/rest/v1/post_platforms", base))
            .header("apikey", &key)
            .query(&[("post_id", format!("eq.{}", post_id)), ("select", "id,social_account_id,platform,attempts,status".into())])
            .bearer_auth(&key)
            .send().await.map_err(|e| e.to_string())?
            .error_for_status().map_err(|e| e.to_string())?
            .json().await.map_err(|e| e.to_string())?;
        
        for pp in pls {
            if pp.status == "published" { continue; }
            let accs: Vec<AccountRow> = client
                .get(format!("{}/rest/v1/social_accounts", base))
                .header("apikey", &key)
                .query(&[("id", format!("eq.{}", pp.social_account_id)), ("select", "id,platform,external_id,access_token,refresh_token,token_expires_at".into())])
                .bearer_auth(&key)
                .send().await.map_err(|e| e.to_string())?
                .error_for_status().map_err(|e| e.to_string())?
                .json().await.map_err(|e| e.to_string())?;
            let mut acc = accs.into_iter().next().ok_or("account non trovato")?;
            
            // Refresh se in scadenza
            fresh_token(client.clone(), &base, &key, &mut acc).await?;
            
            let r = match pp.platform.as_str() {
                "tiktok" => tiktok(&client, &acc, &post, &file, &mv).await,
                "youtube" => youtube(&client, &acc, &post, &file, &mv).await,
                "instagram" => instagram(&client, &base, &key, &acc, &post, &mv).await,
                "facebook" => facebook(&client, &base, &key, &acc, &post, &mv).await,
                _ => Err(format!("piattaforma sconosciuta: {}", pp.platform)),
            };
            
            match r {
                Ok(external_id) => {
                    // Successo: patcha post_platform, inserisci log
                    client
                        .patch(format!("{}/rest/v1/post_platforms?id=eq.{}", base, pp.id))
                        .header("apikey", &key)
                        .json(&serde_json::json!({ "status": "published", "remote_id": external_id, "published_at": chrono_like_now() }))
                        .bearer_auth(&key).send().await.map_err(|e| e.to_string())?
                        .error_for_status().map_err(|e| e.to_string())?;
                    
                    client
                        .post(format!("{}/rest/v1/publication_logs", base))
                        .header("apikey", &key)
                        .json(&serde_json::json!({
                            "post_platform_id": pp.id, "level": "info", "message": format!("pubblicato su {}", pp.platform)
                        }))
                        .bearer_auth(&key).send().await.map_err(|e| e.to_string())?
                        .error_for_status().map_err(|e| e.to_string())?;
                    
                    println!("✓ {} → {}", pp.platform, external_id);
                }
                Err(err) => {
                    let att = pp.attempts + 1;
                    let status = fail_status(att, &err);
                    fail_platform(client.clone(), &base, &key, &pp.id, &err, status, att).await?;
                    
                    if status == "scheduled" {
                        let delay = retry_delay(pp.attempts);
                        requeue(client.clone(), &base, &key, post_id, delay).await?;
                        println!("✗ {} → {} (retry in {}s)", pp.platform, err, delay);
                    } else {
                        println!("✗ {} → {} (status: {})", pp.platform, err, status);
                    }
                }
            }
        }
        
        // Delete il messaggio dalla coda
        rpc(&client, &base, &key, "delete", serde_json::json!({
            "queue_name": QUEUE, "message_id": msg.msg_id
        })).await?;
    }
}

// --- TikTok Direct Post (chunk 5MB, PUT su upload_url) ---
async fn tiktok(c: &reqwest::Client, acc: &AccountRow, post: &PostRow, file: &[u8], mv: &MediaRow) -> Result<String, String> {
    let total = file.len() as i64;
    if mv.kind != "video" { return Err("TikTok: solo video".into()); }
    let chunk_size = 5i64 * 1024 * 1024;
    
    // Query creator_info per privacy_level permessi
    let creator_info: serde_json::Value = c
        .post("https://open.tiktokapis.com/v2/post/publish/creator_info/query/")
        .bearer_auth(&acc.access_token)
        .json(&serde_json::json!({}))
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    let allowed: Vec<String> = creator_info["data"]["privacy_level_options"].as_array()
        .map(|arr| arr.iter().filter_map(|v| v.as_str().map(String::from)).collect())
        .unwrap_or_else(|| vec!["SELF_ONLY".to_string()]);
    let privacy = if allowed.contains(&"PUBLIC_TO_EVERYONE".to_string()) { "PUBLIC_TO_EVERYONE" } else { "SELF_ONLY" };
    
    // Init upload
    let init: serde_json::Value = c
        .post("https://open.tiktokapis.com/v2/post/publish/video/init/")
        .bearer_auth(&acc.access_token)
        .json(&serde_json::json!({
            "post_info": { "title": post.caption.chars().take(150).collect::<String>(), "privacy_level": privacy },
            "source_info": { "source": "FILE_UPLOAD", "video_size": total, "chunk_size": chunk_size, "total_chunk_count": (total + chunk_size - 1) / chunk_size }
        }))
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let upload_url = init["data"]["upload_url"].as_str().ok_or("upload_url mancante")?;
    
    // Upload chunks
    let mut offset = 0i64;
    while offset < total {
        let end = (offset + chunk_size).min(total);
        let chunk = &file[offset as usize..end as usize];
        
        c.put(upload_url)
            .header("Content-Range", format!("bytes {}-{}/{}", offset, end - 1, total))
            .header("Content-Type", mv.mime_type.clone())
            .body(chunk.to_vec())
            .send().await.map_err(|e| e.to_string())?;
        
        offset = end;
    }
    
    // Poll status (max 60s)
    let publish_id = init["data"]["publish_id"].as_str().ok_or("publish_id mancante")?;
    for _ in 0..20 {
        let status: serde_json::Value = c
            .post("https://open.tiktokapis.com/v2/post/publish/status/fetch/")
            .bearer_auth(&acc.access_token)
            .json(&serde_json::json!({ "publish_id": publish_id }))
            .send().await.map_err(|e| e.to_string())?
            .json().await.map_err(|e| e.to_string())?;
        
        if status["data"]["status"].as_str() == Some("PUBLISH_COMPLETE") { return Ok(publish_id.to_string()); }
        if status["data"]["status"].as_str() == Some("FAILED") { return Err(format!("TikTok failed: {}", status)); }
        tokio::time::sleep(Duration::from_secs(3)).await;
    }
    Ok(publish_id.to_string())
}

// --- YouTube upload ---
async fn youtube(c: &reqwest::Client, acc: &AccountRow, post: &PostRow, file: &[u8], mv: &MediaRow) -> Result<String, String> {
    if mv.kind != "video" { return Err("YouTube: solo video".into()); }
    
    let init = c
        .post("https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status")
        .bearer_auth(&acc.access_token)
        .header("X-Upload-Content-Type", mv.mime_type.clone())
        .header("X-Upload-Content-Length", mv.size_bytes.to_string())
        .json(&serde_json::json!({
            "snippet": { "title": post.caption.chars().take(100).collect::<String>(), "categoryId": "22" },
            "status": { "privacyStatus": "public" }
        }))
        .send().await.map_err(|e| e.to_string())?;
    
    let upload_url = init.headers().get("location").and_then(|v| v.to_str().ok()).ok_or("upload_url mancante")?;
    
    let res: serde_json::Value = c
        .put(upload_url)
        .header("Content-Type", mv.mime_type.clone())
        .body(file.to_vec())
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let video_id = res["id"].as_str().ok_or("video_id mancante")?;
    Ok(video_id.to_string())
}

// --- Instagram (Graph API) ---
async fn instagram(c: &reqwest::Client, base: &str, key: &str, acc: &AccountRow, post: &PostRow, mv: &MediaRow) -> Result<String, String> {
    // Crea signed URL dal storage
    let signed: serde_json::Value = c
        .post(format!("{}/storage/v1/object/sign/media/{}", base, mv.storage_path))
        .header("apikey", key)
        .json(&serde_json::json!({ "expiresIn": 3600 }))
        .bearer_auth(key)
        .send().await.map_err(|e| e.to_string())?
        .error_for_status().map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let signed_url = signed["signedURL"].as_str().ok_or("signedURL mancante")?;
    let media_url = format!("{}{}", base, signed_url);
    
    let params = if mv.kind == "video" {
        vec![("access_token", acc.access_token.as_str()), ("media_type", "REELS"), ("video_url", media_url.as_str()), ("caption", post.caption.as_str())]
    } else {
        vec![("access_token", acc.access_token.as_str()), ("image_url", media_url.as_str()), ("caption", post.caption.as_str())]
    };
    
    // Crea container
    let container: serde_json::Value = c
        .post(format!("https://graph.facebook.com/v21.0/{}/media", acc.external_id))
        .query(&params)
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let container_id = container["id"].as_str().ok_or("container_id mancante")?;
    let container_id = container_id.to_string();
    
    // Poll status (max 60s)
    for _ in 0..20 {
        let status: serde_json::Value = c
            .get(format!("https://graph.facebook.com/v21.0/{}", container_id))
            .query(&[("fields", "status_code"), ("access_token", acc.access_token.as_str())])
            .send().await.map_err(|e| e.to_string())?
            .json().await.map_err(|e| e.to_string())?;
        
        if status["status_code"].as_str() == Some("FINISHED") { break; }
        if status["status_code"].as_str() == Some("ERROR") { return Err(format!("IG processing: {}", status)); }
        tokio::time::sleep(Duration::from_secs(3)).await;
    }
    
    // Pubblica
    let publish: serde_json::Value = c
        .post(format!("https://graph.facebook.com/v21.0/{}/media_publish", acc.external_id))
        .query(&[("access_token", acc.access_token.as_str()), ("creation_id", container_id.as_str())])
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let media_id = publish["id"].as_str().ok_or("media_id mancante")?;
    Ok(media_id.to_string())
}

// --- Facebook (Graph API) ---
async fn facebook(c: &reqwest::Client, base: &str, key: &str, acc: &AccountRow, post: &PostRow, mv: &MediaRow) -> Result<String, String> {
    // Crea signed URL dal storage
    let signed: serde_json::Value = c
        .post(format!("{}/storage/v1/object/sign/media/{}", base, mv.storage_path))
        .header("apikey", key)
        .json(&serde_json::json!({ "expiresIn": 3600 }))
        .bearer_auth(key)
        .send().await.map_err(|e| e.to_string())?
        .error_for_status().map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let signed_url = signed["signedURL"].as_str().ok_or("signedURL mancante")?;
    let media_url = format!("{}{}", base, signed_url);
    
    let url = if mv.kind == "video" {
        format!("https://graph.facebook.com/v21.0/{}/videos", acc.external_id)
    } else {
        format!("https://graph.facebook.com/v21.0/{}/photos", acc.external_id)
    };
    
    let body = if mv.kind == "video" {
        vec![("access_token", acc.access_token.as_str()), ("file_url", media_url.as_str()), ("description", post.caption.as_str())]
    } else {
        vec![("access_token", acc.access_token.as_str()), ("url", media_url.as_str()), ("caption", post.caption.as_str())]
    };
    
    let res: serde_json::Value = c
        .post(&url)
        .query(&body)
        .send().await.map_err(|e| e.to_string())?
        .json().await.map_err(|e| e.to_string())?;
    
    let post_id = res["id"].as_str().or(res["post_id"].as_str()).ok_or("post_id mancante")?;
    Ok(post_id.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    
    #[test]
    fn test_retry_delay() {
        assert_eq!(retry_delay(0), 60);
        assert_eq!(retry_delay(1), 300);
        assert_eq!(retry_delay(2), 900);
        assert_eq!(retry_delay(3), 900);
    }
    
    #[test]
    fn test_fail_status() {
        assert_eq!(fail_status(0, "token_expired"), "requires_action");
        assert_eq!(fail_status(0, "network error"), "scheduled");
        assert_eq!(fail_status(3, "error"), "failed");
    }
    
    #[test]
    fn test_chrono_like_now() {
        let now = chrono_like_now();
        assert!(now.len() > 10);
        assert!(now.contains('T'));
        assert!(now.ends_with('Z'));
    }
    
    #[test]
    fn test_chrono_like_now_offset() {
        let now = chrono_like_now_offset(3600);
        assert!(now.len() > 10);
        assert!(now.contains('T'));
        assert!(now.ends_with('Z'));
    }
}