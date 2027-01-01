# Run interactively or from a single, non-overlapping scheduled job.
# Select only reference and category. Never retrieve a customer address, text or diagnostics.
[CmdletBinding()]
param([Security.SecureString] $Destination)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
if (!$Destination) { $Destination = Read-Host -AsSecureString 'Alert inbox' }
$wr = Join-Path $PSScriptRoot 'node_modules/.bin/wrangler.cmd'
$deployment = Join-Path $PSScriptRoot '.wrangler/pages'
$env:WRANGLER_SEND_METRICS = 'false'
function Invoke-DialbirdCaseQuery([string] $Query) {
    $raw = & $wr d1 execute DB --remote --command=$Query --json
    if ($LASTEXITCODE) { throw 'Cloudflare D1 query failed. Check Wrangler authentication.' }
    $item = @($raw | ConvertFrom-Json)[0]
    if (!$item.success) { throw 'Cloudflare D1 query unsuccessful.' }
    return $item
}
Push-Location $deployment
try {
    $query = "SELECT reference, (email IS NOT NULL) AS contact FROM cases WHERE notification='pending' AND submitted < datetime('now','-2 minutes') ORDER BY submitted LIMIT 25"
    $cases = @((Invoke-DialbirdCaseQuery $query).results)
    if ($cases.Count -eq 0) { Write-Output 'No pending alerts.'; return }
    $lines = foreach ($case in $cases) {
        if ($case.reference -cnotmatch '^[a-f0-9]{32}$') { throw 'Invalid case reference' }
        $label = if ($case.contact) { 'Privacy inquiry' } else { 'App feedback' }
        "$label - $($case.reference)"
    }
    $title = "Dialbird support - $($cases.Count) pending " + $(if ($cases.Count -eq 1){'case'} else {'cases'})
    $text = "Open Cloudflare D1, dialbird-support, cases. Look up the following references." + [Environment]::NewLine + ($lines -join [Environment]::NewLine)
    $json = @{name='Dialbird';_subject=$title;message=$text} | ConvertTo-Json -Compress
    $address = [PSCredential]::new('notification',$Destination).GetNetworkCredential().Password.Trim()
    if ($address -notmatch '^[^\s/@?#]+@[^\s/@?#]+$') { throw 'Invalid destination' }
    try {
        $options = @{
            Uri = 'https://formsubmit.co/ajax/' + [Uri]::EscapeDataString($address).Replace('%40','@')
            Method = 'POST'
            Headers = @{Origin='https://dialbird.pages.dev';Referer='https://dialbird.pages.dev/privacy';Accept='application/json'}
            MaximumRedirection = 0
            ContentType = 'application/json'
            Body = $json
            TimeoutSec = 20
        }
        $result = Invoke-RestMethod @options
    } catch {
        throw 'Relay unavailable. Cases left pending.'
    } finally { $address=$null; $options=$null }
    if ("$($result.success)" -ne 'true' -or "$($result.message)" -match 'activat|confirm|captcha') {
        throw 'Relay did not accept delivery. Cases left pending.'
    }
    $ids = ($cases | ForEach-Object { "'$($_.reference)'" }) -join ','
    $updated = Invoke-DialbirdCaseQuery "UPDATE cases SET notification='accepted', relay_result='formsubmit_digest' WHERE notification='pending' AND reference IN ($ids)"
    Write-Output "FormSubmit accepted a digest for $($updated.meta.changes) cases."
} finally { Pop-Location }
