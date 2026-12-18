# SocialFlow — setup rapido
# Uso: .\setup.ps1 -ProjectRef abcdefghijklmnop -TikTokKey xxx -TikTokSecret yyy -GoogleId xxx -GoogleSecret yyy -MetaId xxx -MetaSecret yyy
# Poi: supabase db push (oppure incolla schema.sql nel SQL Editor)

param(
    [Parameter(Mandatory=$true)]
    [string]$ProjectRef,
    [Parameter(Mandatory=$true)]
    [string]$TikTokKey,
    [Parameter(Mandatory=$true)]
    [string]$TikTokSecret,
    [Parameter(Mandatory=$true)]
    [string]$GoogleId,
    [Parameter(Mandatory=$true)]
    [string]$GoogleSecret,
    [Parameter(Mandatory=$true)]
    [string]$MetaId,
    [Parameter(Mandatory=$true)]
    [string]$MetaSecret
)

$ErrorActionPreference = "Stop"

# Genera CRON_SECRET casuale
$CronSecret = -join ((48..57) + (65..90) + (97..122) | Get-Random -Count 32 | ForEach-Object {[char]$_})

Write-Host "=== SocialFlow setup ===" -ForegroundColor Cyan
Write-Host "Project ref: $ProjectRef"
Write-Host "CRON_SECRET generato: $CronSecret"

# 1. Secrets Supabase
Write-Host "`n[1/4] Impostazione secrets..." -ForegroundColor Yellow
supabase secrets set TIKTOK_CLIENT_KEY=$TikTokKey TIKTOK_CLIENT_SECRET=$TikTokSecret
supabase secrets set GOOGLE_CLIENT_ID=$GoogleId GOOGLE_CLIENT_SECRET=$GoogleSecret
supabase secrets set META_APP_ID=$MetaId META_APP_SECRET=$MetaSecret
supabase secrets set CRON_SECRET=$CronSecret
supabase secrets set SF_REDIRECT_BASE="https://$ProjectRef.supabase.co/functions/v1"

# 2. Vault cron_secret
Write-Host "`n[2/4] Creazione vault cron_secret..." -ForegroundColor Yellow
supabase db query "select vault.create_secret('$CronSecret', 'cron_secret');"

# 3. Deploy Edge Function
Write-Host "`n[3/4] Deploy Edge Function..." -ForegroundColor Yellow
supabase functions deploy publish-worker --no-verify-jwt

# 4. Istruzioni finali
Write-Host "`n[4/4] Setup completato!" -ForegroundColor Green
Write-Host "`nOra esegui nel SQL Editor di Supabase:" -ForegroundColor Cyan
Write-Host "  set app.project_ref = '$ProjectRef';"
Write-Host "  -- poi incolla supabase/schema.sql"
Write-Host "`nNell'app Android: modifica android/app/build.gradle.kts con il tuo URL e chiave anon."