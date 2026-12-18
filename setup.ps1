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
    [string]$MetaSecret,
    [Parameter(Mandatory=$false)]
    [string]$AnonKey = ""
)

$ErrorActionPreference = "Stop"

# Genera CRON_SECRET casuale
$CronSecret = -join ((48..57) + (65..90) + (97..122) | Get-Random -Count 32 | ForEach-Object {[char]$_})

Write-Host "=== SocialFlow setup ===" -ForegroundColor Cyan
Write-Host "Project ref: $ProjectRef"
Write-Host "CRON_SECRET generato: $CronSecret"

# 1. Secrets Supabase
Write-Host "`n[1/5] Impostazione secrets..." -ForegroundColor Yellow
supabase secrets set --remote TIKTOK_CLIENT_KEY=$TikTokKey TIKTOK_CLIENT_SECRET=$TikTokSecret
supabase secrets set --remote GOOGLE_CLIENT_ID=$GoogleId GOOGLE_CLIENT_SECRET=$GoogleSecret
supabase secrets set --remote META_APP_ID=$MetaId META_APP_SECRET=$MetaSecret
supabase secrets set --remote CRON_SECRET=$CronSecret
supabase secrets set --remote SF_REDIRECT_BASE="https://$ProjectRef.supabase.co/functions/v1"

# 2. Vault cron_secret
Write-Host "`n[2/5] Creazione vault cron_secret..." -ForegroundColor Yellow
supabase db query --remote=$ProjectRef "select vault.create_secret('$CronSecret', 'cron_secret');"

# 3. Deploy Edge Function
Write-Host "`n[3/5] Deploy Edge Function..." -ForegroundColor Yellow
supabase functions deploy --remote publish-worker --no-verify-jwt

# 4. Android local.properties
Write-Host "`n[4/5] Android local.properties..." -ForegroundColor Yellow
$LocalPropsPath = "android\local.properties"
if (Test-Path $LocalPropsPath) {
    Write-Host "  File già esistente, salto." -ForegroundColor Gray
} else {
    $SupabaseUrl = "https://$ProjectRef.supabase.co"
    $AnonKeyValue = if ($AnonKey) { $AnonKey } else { "TUO-ANON-KEY" }
    $SdkPath = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
    $SdkPath = $SdkPath -replace '\\', '/'
    @"
sdk.dir=$SdkPath
SUPABASE_URL=$SupabaseUrl
SUPABASE_ANON_KEY=$AnonKeyValue
"@ | Set-Content $LocalPropsPath -Encoding UTF8
    Write-Host "  Creato $LocalPropsPath" -ForegroundColor Green
}

# 5. Istruzioni finali
Write-Host "`n[5/5] Setup completato!" -ForegroundColor Green
Write-Host "`nOra esegui nel SQL Editor di Supabase:" -ForegroundColor Cyan
Write-Host "  set app.project_ref = '$ProjectRef';"
Write-Host "  -- poi incolla supabase/schema.sql e supabase/schema_trigger.sql"
Write-Host "`nBuild Android: cd android; `$env:ANDROID_HOME = \"$env:LOCALAPPDATA\Android\Sdk\"; .\gradlew.bat assembleDebug"
Write-Host "  (richiede JAVA_HOME verso JDK 17, es. C:\Program Files\Microsoft\jdk-17...)" -ForegroundColor Gray
