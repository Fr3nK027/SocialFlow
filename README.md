# SocialFlow — multipublisher gratuito TikTok/Instagram/YouTube/Facebook

Carica una volta. Scrivi una descrizione. Seleziona i social. Pubblica ovunque.

## Struttura

```
supabase/schema.sql                  DB: tabelle, RLS, cron, coda pgmq
supabase/schema_trigger.sql          Trigger updated_at su posts (da eseguire dopo schema.sql)
supabase/functions/publish-worker/   Edge Function: OAuth + pubblicazione + worker coda
rust/worker/                         Worker Rust (elaborazioni pesanti, chunk upload, polling)
android/                             App Kotlin + Compose + Material3 (5 sezioni)
```

## Setup (costo zero, piano Free Supabase)

1. Crea progetto su supabase.com (free).
2. Incolla `supabase/schema.sql` nel SQL Editor, poi `supabase/schema_trigger.sql` (trigger `updated_at` su posts).
3. Crea le 4 app developer (passi sotto) e metti le chiavi:
   ```
   supabase secrets set --remote TIKTOK_CLIENT_KEY=... TIKTOK_CLIENT_SECRET=...
   supabase secrets set --remote META_APP_ID=... META_APP_SECRET=...
   supabase secrets set --remote GOOGLE_CLIENT_ID=... GOOGLE_CLIENT_SECRET=...
   supabase secrets set --remote CRON_SECRET=<stringa-lunga-casuale>
   supabase secrets set --remote SF_REDIRECT_BASE=https://<project>.supabase.co/functions/v1
   ```
4. Crea il secret cron nel vault e imposta il project ref:
   ```sql
   select vault.create_secret('la-stessa-stringa-di-CRON_SECRET', 'cron_secret');
   set app.project_ref = 'abcdefghijklmnop';
   ```
   Il project ref è la parte in `https://<project>.supabase.co`.
5. `supabase functions deploy --remote publish-worker --no-verify-jwt`
6. Copia `android/local.properties.example` in `android/local.properties`, metti il tuo project ref e la chiave anon Supabase, poi `$env:ANDROID_HOME = "C:\Users\TUO-UTENTE\AppData\Local\Android\Sdk"; ./gradlew assembleDebug` (JAVA_HOME verso JDK 17, ANDROID_HOME verso SDK).
7. Worker Rust (opzionale, per upload pesanti): `SF_SUPABASE_URL=https://xxx.supabase.co SF_SERVICE_KEY=eyJ... cargo run -p sf-worker`

## Limiti dei piani gratuiti (da monitorare)

- Supabase Free: 500MB DB, 1GB storage, 50k MAU, function invocations 500k/mese. Sufficienti per uso personale.
- TikTok Direct Post non auditato: post in modalità privata, max 5 utenti/24h. Per post pubblici serve l'audit TikTok.
- Instagram: richiede account Business/Creator collegato a una Facebook Page. Video = REELS con URL pubblico (signed URL 1h).
- YouTube: da dic 2025 `videos.insert` costa 1 unit nel bucket "Video Uploads" separato (~100 upload/giorno).
- Facebook: token pagina con `publish_actions`.

## Approvazioni piattaforme

**TikTok** (developers.tiktok.com): crea app → prodotto "Content Posting API" → scope `video.publish`, `user.info.basic` → redirect URI `https://<project>.supabase.co/functions/v1/publish-worker?oauth-callback&tiktok=1` (il worker usa `SF_REDIRECT_BASE`). Per post pubblici: audit.

**Meta/Instagram** (developers.facebook.com): crea app Business → prodotti Instagram Graph API + Facebook Login → permessi `instagram_content_publish`, `pages_show_list`, `publish_actions` → OAuth con `META_APP_ID/SECRET`. L'utente IG deve essere Professional e collegato a una Page.

**Google/YouTube** (console.cloud.google.com): abilita YouTube Data API v3 → OAuth client (Desktop) → redirect URI `https://<project>.supabase.co/functions/v1/publish-worker?oauth-callback&google=1` → scope upload + yt-analytics. Per app in "Testing" i token scadono in 7 giorni: pubblica in "Production".

## Stati di pubblicazione

Indipendenti per piattaforma: `draft`, `scheduled`, `uploading`, `published`, `failed`, `requires_action`. Un fallimento non blocca le altre piattaforme. Retry automatico fino a 3 tentativi (coda pgmq), poi `failed` con retry manuale.

## Cosa funziona / cosa attende approvazione

- Funziona subito: DB+RLS, coda, cron, Edge Function OAuth, worker Rust (compila, upload chunk TikTok, resumable YouTube, multipart IG/FB), app Android (5 sezioni, login, upload, programmazione, OAuth, sync analytics).
- Attende le tue chiavi API: OAuth reale delle 4 piattaforme, post reali. Test end-to-end fatti solo dopo aver creato le app developer e impostato i secrets.

## Stato verifiche (18/12/2026)

- `$env:ANDROID_HOME = "C:\Users\TUO-UTENTE\AppData\Local\Android\Sdk"; gradlew.bat assembleDebug` → BUILD SUCCESSFUL.
- `cargo build -p sf-worker` → OK (solo warning: `post` non usato in tiktok, dipendenza `uuid` inutilizzata).
- `deno test` Edge Function → 12/12 passati.
- `deno check` Edge Function → OK.
- Bug corretti: action `enqueue` mancante nell'Edge Function, YouTube URL da header Location, TikTok poll 60s, FB FormData con nome file, dedup `status=published` in worker e Edge Function, worker Rust scarica il file reale da Storage.
- API supabase-kt 3.0.3: `sessionStatus` (StateFlow<SessionStatus>), `Order.ASCENDING/DESCENDING`, `DatePicker(state=)`, `TimePicker(state=)`, Coil 2.7.0 aggiunta.
- `intent.data?.host` in MainActivity (non `intent.host`).
- `@OptIn(ExperimentalMaterial3Api::class)` su Calendar/Analytics/Publish per DatePicker/TimePicker.

## Shortcut noti

- `media_file_id` presente nello schema (`posts.media_file_id uuid references media_files(id)`), usato da Publish.kt e dal worker Rust.
- Analytics: sincronizzazione manuale via pulsante "Sync" in Dashboard (POST `?action=sync`) e in Calendar. Sync automatica via cron non ancora attiva.
- Account screen: OAuth presente — bottoni per piattaforma chiamano `?action=oauth_start&platform=...` e aprono il browser (Dashboard.kt righe 249-286).

