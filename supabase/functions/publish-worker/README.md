# SocialFlow — publish-worker Edge Function

## Deploy

```bash
supabase functions deploy publish-worker --no-verify-jwt
```

## Variabili d'ambiente richieste

Segrete (obbligatorie, senza queste la funzione crasha all'avvio):

| Variabile | Cosa | Dove |
|---|---|---|
| `SUPABASE_URL` | URL progetto | Dashboard Supabase → Settings → API |
| `SUPABASE_SERVICE_ROLE_KEY` | Chiave service_role | Dashboard Supabase → Settings → API |
| `CRON_SECRET` | Stringa casuale lunga | Genera tu, poi: `select vault.create_secret('la-stringa', 'cron_secret');` |
| `TIKTOK_CLIENT_KEY` | Client key TikTok | [TikTok Developers](https://developers.tiktok.com) |
| `TIKTOK_CLIENT_SECRET` | Client secret TikTok | Idem |
| `GOOGLE_CLIENT_ID` | Client ID Google | [Google Cloud Console](https://console.cloud.google.com) |
| `GOOGLE_CLIENT_SECRET` | Client secret Google | Idem |
| `META_APP_ID` | App ID Facebook/Meta | [Meta Developers](https://developers.facebook.com) |
| `META_APP_SECRET` | App secret Facebook/Meta | Idem |

Opzionale:

| Variabile | Default | Cosa |
|---|---|---|
| `SF_REDIRECT_BASE` | `${SUPABASE_URL}/functions/v1` | Base URL per redirect OAuth |

## Setup variabili su Supabase

```bash
supabase secrets set TIKTOK_CLIENT_KEY=xxx TIKTOK_CLIENT_SECRET=yyy
supabase secrets set GOOGLE_CLIENT_ID=xxx GOOGLE_CLIENT_SECRET=yyy
supabase secrets set META_APP_ID=xxx META_APP_SECRET=yyy
supabase secrets set CRON_SECRET=una-stringa-lunga-casuale
```

## Azioni

La funzione espone più azioni via query parameter `?action=`:

- `enqueue` — accoda un post (Bearer JWT utente)
- `oauth_start` — avvia OAuth per piattaforma (Bearer JWT utente)
- `callback` — gestisce callback OAuth (senza auth, state validato)
- `retry` — riprova post fallito (Bearer JWT utente)
- `sync` — sincronizza analytics (Bearer JWT utente)
- `process` — processa coda pgmq (Bearer CRON_SECRET, chiamata dal cron)

## Cron

Il cron in `schema.sql` chiama `process` ogni minuto con Bearer = `CRON_SECRET`.
Prima imposta il project ref:

```sql
set app.project_ref = 'abcdefghijklmnop';
-- poi esegui il blocco DO in schema.sql
```

## Test

```bash
deno test  # 12 test su lib.ts
deno check index.ts  # type check
```