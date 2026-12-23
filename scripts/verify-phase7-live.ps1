[CmdletBinding()]
param([string]$BaseUrl = "http://localhost:8080")

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Net.Http

$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot
$baseUrl = $BaseUrl.TrimEnd("/")
$baseUri = $null
if (-not [Uri]::TryCreate($baseUrl, [UriKind]::Absolute, [ref]$baseUri) -or
    $baseUri.Scheme -notin @("http", "https")) {
    throw "BaseUrl must be an absolute HTTP or HTTPS URL"
}
$remoteMode = -not $baseUri.IsLoopback

$script:checks = [System.Collections.Generic.List[object]]::new()
$script:failure = $null
$script:disableFailure = $null
$script:remoteEvalUnavailable = $false
$script:localEvalEnabled = $false

function Add-Check {
    param([string]$Name, [string]$Result, [string]$Details)
    $script:checks.Add([pscustomobject]@{
        Name = $Name
        Result = $Result
        Details = $Details
    })
}

function Read-LocalEnvValue {
    param([string]$Name)
    if (-not (Test-Path ".env")) {
        return $null
    }
    foreach ($line in Get-Content ".env") {
        if ($line -match ("^\s*" + [regex]::Escape($Name) + "\s*=\s*(.*?)\s*$")) {
            $value = $Matches[1]
            if ($value.Length -ge 2 -and
                (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                 ($value.StartsWith("'") -and $value.EndsWith("'")))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            return $value
        }
    }
    return $null
}

function Invoke-Compose {
    param([string[]]$ComposeArgs)
    & docker compose @ComposeArgs
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose $($ComposeArgs -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Wait-ForHealth {
    param([int]$TimeoutSeconds = 120)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $health = Invoke-RestMethod -Uri "$baseUrl/health" -Method Get -TimeoutSec 5
            if ($health.status -eq "UP" -and
                $health.components.database.status -eq "UP" -and
                $health.components.redis.status -eq "UP") {
                return
            }
        } catch {
            # Retry until startup is complete; do not surface response details here.
        }
        Start-Sleep -Seconds 2
    }
    throw "Application health did not report database and Redis UP within $TimeoutSeconds seconds"
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token,
        [string]$Body,
        [hashtable]$ExtraHeaders,
        [int]$ExpectedStatus = 0,
        [int]$TimeoutSeconds = 60
    )

    $client = [System.Net.Http.HttpClient]::new()
    $client.Timeout = [TimeSpan]::FromSeconds($TimeoutSeconds)
    $request = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::new($Method), "$baseUrl$Path")
    $response = $null
    try {
        if (-not [string]::IsNullOrWhiteSpace($Token)) {
            $null = $request.Headers.TryAddWithoutValidation("Authorization", "Bearer $Token")
        }
        if ($null -ne $ExtraHeaders) {
            foreach ($name in $ExtraHeaders.Keys) {
                $null = $request.Headers.TryAddWithoutValidation(
                    [string]$name, [string]$ExtraHeaders[$name])
            }
        }
        if (-not [string]::IsNullOrEmpty($Body)) {
            $request.Content = [System.Net.Http.StringContent]::new(
                $Body, [System.Text.Encoding]::UTF8, "application/json")
        }
        $response = $client.SendAsync($request).GetAwaiter().GetResult()
        $content = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        $result = [pscustomobject]@{
            StatusCode = [int]$response.StatusCode
            Content = $content
        }
        if ($ExpectedStatus -ne 0 -and $result.StatusCode -ne $ExpectedStatus) {
            throw "$Method $Path returned HTTP $($result.StatusCode), expected $ExpectedStatus"
        }
        return $result
    } finally {
        if ($null -ne $response) { $response.Dispose() }
        $request.Dispose()
        $client.Dispose()
    }
}

function Invoke-JsonApi {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token,
        [string]$Body,
        [hashtable]$ExtraHeaders,
        [int]$ExpectedStatus,
        [int]$TimeoutSeconds = 60
    )
    $result = Invoke-Api -Method $Method -Path $Path -Token $Token `
        -Body $Body -ExtraHeaders $ExtraHeaders -ExpectedStatus $ExpectedStatus `
        -TimeoutSeconds $TimeoutSeconds
    if ([string]::IsNullOrWhiteSpace($result.Content)) {
        return $null
    }
    try {
        return ($result.Content | ConvertFrom-Json)
    } catch {
        throw "$Method $Path returned invalid JSON"
    }
}

function New-SignedPayment {
    param([string]$OrderId, [int]$Amount, [string]$Secret)
    $eventId = "phase7-live-" + [guid]::NewGuid().ToString()
    $body = '{"id":"' + $eventId + '","type":"payment.succeeded","data":{"order_id":"' +
        $OrderId + '","amount":' + $Amount + '}}'
    $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $hmac = [System.Security.Cryptography.HMACSHA256]::new(
        [System.Text.Encoding]::UTF8.GetBytes($Secret))
    try {
        $digest = $hmac.ComputeHash(
            [System.Text.Encoding]::UTF8.GetBytes("$timestamp.$body"))
    } finally {
        $hmac.Dispose()
    }
    $hex = ([System.BitConverter]::ToString($digest)).Replace("-", "").ToLowerInvariant()
    return [pscustomobject]@{
        Body = $body
        Signature = "t=$timestamp,v1=$hex"
    }
}

function Invoke-LocationPing {
    param($Rider, [double]$Lat, [double]$Lng)
    $body = (@{lat = $Lat; lng = $Lng} | ConvertTo-Json -Compress)
    $null = Invoke-JsonApi -Method "POST" `
        -Path "/api/riders/$($Rider.id)/location" -Token $Rider.token `
        -Body $body -ExpectedStatus 200
}

function Wait-ForOffer {
    param($Rider, [string]$OrderId, [int]$TimeoutSeconds = 45)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $offers = Invoke-JsonApi -Method "GET" `
            -Path "/api/riders/$($Rider.id)/offers" -Token $Rider.token `
            -ExpectedStatus 200
        foreach ($offer in $offers.offers) {
            if ($offer.order_id -eq $OrderId) {
                return $offer
            }
        }
        Start-Sleep -Milliseconds 500
    }
    throw "Dispatch did not offer the order to the test rider within $TimeoutSeconds seconds"
}

function Get-StatusMatches {
    param([string]$Answer, [string]$ExpectedStatus)
    $allStatuses = @("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED")
    $found = [System.Collections.Generic.List[string]]::new()
    foreach ($statusName in $allStatuses) {
        if ([regex]::IsMatch($Answer, "\b$([regex]::Escape($statusName))\b",
                [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)) {
            $found.Add($statusName)
        }
    }
    return $found.Count -eq 1 -and $found[0] -eq $ExpectedStatus
}

function Get-EtaMatches {
    param($Answer, $EtaSeconds)
    if ($null -eq $EtaSeconds) {
        return $Answer -match "(?i)\beta\b.*\bunavailable\b" -and
            $Answer -notmatch "\b\d+\b"
    }
    $expected = [string][int]$EtaSeconds
    if (-not [regex]::IsMatch(
            $Answer, "(?i)\b$([regex]::Escape($expected))\s+seconds?\b")) {
        return $false
    }
    foreach ($number in [regex]::Matches($Answer, "\b\d+\b")) {
        if ($number.Value -ne $expected) {
            return $false
        }
    }
    return $true
}

function Invoke-SupportQuestion {
    param(
        [string]$Stage,
        [string]$Question,
        [string]$OrderId,
        [string]$CustomerToken,
        [string]$ExpectedPaymentStatus,
        [string]$ExpectedStatus
    )
    $body = (@{order_id = $OrderId; question = $Question} | ConvertTo-Json -Compress)
    $support = Invoke-JsonApi -Method "POST" -Path "/api/support/ask" `
        -Token $CustomerToken -Body $body -ExpectedStatus 200 -TimeoutSeconds 60
    $order = Invoke-JsonApi -Method "GET" -Path "/api/orders/$OrderId" `
        -Token $CustomerToken -ExpectedStatus 200
    $fallbackText = [string]$support.fallback_reason
    if ([string]::IsNullOrWhiteSpace($fallbackText)) { $fallbackText = "NONE" }

    Write-Output ""
    Write-Output "Stage: $Stage"
    Write-Output "Question: $Question"
    Write-Output "Answer: $($support.answer)"
    Write-Output "Source: $($support.mode)"
    Write-Output "Fallback reason: $fallbackText"
    Write-Output "Fallback check: $($support.fallback_check)"
    Write-Output "Facts:"
    Write-Output ($support.facts | ConvertTo-Json -Depth 12)

    $statusOk = $order.status -eq $ExpectedStatus -and
        $order.status -eq $support.facts.order.status -and
        (Get-StatusMatches -Answer $support.answer -ExpectedStatus $order.status)
    $etaOk = Get-EtaMatches -Answer $support.answer `
        -EtaSeconds $support.facts.eta.eta_seconds
    $paymentOk = $support.facts.order.payment_status -eq $ExpectedPaymentStatus
    $modeOk = $support.mode -in @("MODEL", "TEMPLATE")
    $allowedFallbackReasons = @(
        "LLM_NOT_CONFIGURED", "RATE_LIMIT_OR_QUOTA", "TIMEOUT",
        "TOOL_CALL_ERROR", "ANSWER_CONTRADICTS_FACTS", "MODEL_UNAVAILABLE")
    $fallbackReasonOk = if ($support.mode -eq "MODEL") {
        $null -eq $support.fallback_reason
    } else {
        $support.fallback_reason -in $allowedFallbackReasons
    }
    $allowedFallbackChecks = @(
        "EMPTY_ANSWER", "STATUS_MISSING_OR_MISMATCHED", "MULTIPLE_ORDER_STATUSES",
        "DELAY_REASON_MISSING_OR_MISMATCHED", "MULTIPLE_DELAY_REASONS",
        "ETA_UNAVAILABLE_NOT_STATED", "ETA_UNAVAILABLE_HAS_NUMBER",
        "ETA_SECONDS_MISSING_OR_MISMATCHED", "UNEXPECTED_NUMERIC_VALUE")
    $fallbackCheckOk = if ($support.fallback_reason -eq "ANSWER_CONTRADICTS_FACTS") {
        $support.fallback_check -in $allowedFallbackChecks
    } else {
        $null -eq $support.fallback_check
    }
    if ($null -ne $order.PSObject.Properties["eta_seconds"]) {
        $etaOk = $etaOk -and $support.facts.eta.eta_seconds -eq $order.eta_seconds
        $etaSource = "GET /api/orders response"
    } else {
        $etaSource = "facts.eta from get_eta tool; GET /api/orders exposes status and total only"
    }

    if ($statusOk -and $etaOk -and $paymentOk -and $modeOk -and
        $fallbackReasonOk -and $fallbackCheckOk) {
        Add-Check -Name "$Stage / $Question" -Result "PASS" `
            -Details "Answer matches GET status $($order.status); ETA matches $etaSource; payment=$ExpectedPaymentStatus."
    } else {
        $issues = [System.Collections.Generic.List[string]]::new()
        if (-not $statusOk) { $issues.Add("answer/status does not match GET status $($order.status)") }
        if (-not $etaOk) { $issues.Add("answer ETA does not match the authoritative ETA facts") }
        if (-not $paymentOk) { $issues.Add("payment fact is not $ExpectedPaymentStatus") }
        if (-not $modeOk) { $issues.Add("answer source must be MODEL or TEMPLATE") }
        if (-not $fallbackReasonOk) { $issues.Add("fallback_reason is missing or not an approved fixed code") }
        if (-not $fallbackCheckOk) { $issues.Add("fallback_check is missing or unexpected") }
        Add-Check -Name "$Stage / $Question" -Result "FAIL" -Details ($issues -join "; ")
    }
}

function Invoke-StageQuestions {
    param([string]$Stage, [string]$OrderId, [string]$CustomerToken,
        [string]$ExpectedStatus)
    Invoke-SupportQuestion -Stage $Stage -Question "Where is my order?" `
        -OrderId $OrderId -CustomerToken $CustomerToken `
        -ExpectedPaymentStatus "PAID" -ExpectedStatus $ExpectedStatus
    Invoke-SupportQuestion -Stage $Stage -Question "Why is it late?" `
        -OrderId $OrderId -CustomerToken $CustomerToken `
        -ExpectedPaymentStatus "PAID" -ExpectedStatus $ExpectedStatus
}

try {
    if ($remoteMode) {
        Wait-ForHealth
    } else {
        if (-not (Test-Path ".env")) {
            throw "Repository .env is missing; configure it before local verification"
        }
        $env:EVAL_HOOKS_ENABLED = "true"
        $script:localEvalEnabled = $true
        Invoke-Compose -ComposeArgs @("up", "-d", "mysql", "redis")
        Invoke-Compose -ComposeArgs @("up", "--build", "-d", "--force-recreate", "app")
        Wait-ForHealth
    }
    Add-Check -Name "Application, MySQL and Redis health" -Result "PASS" `
        -Details "Health endpoint reports the application, database and Redis UP."

    $emptyAuthBody = (@{
        order_id = "00000000-0000-0000-0000-000000000001"
        question = "Where is my order?"
    } | ConvertTo-Json -Compress)
    $unauthenticated = Invoke-Api -Method "POST" -Path "/api/support/ask" `
        -Body $emptyAuthBody -ExpectedStatus 401
    $unauthError = $unauthenticated.Content | ConvertFrom-Json
    if ($unauthError.error.code -ne "UNAUTHORIZED") {
        throw "Support request without a token did not return UNAUTHORIZED"
    }
    Add-Check -Name "Missing token is refused" -Result "PASS" `
        -Details "POST /api/support/ask without a token returns 401 UNAUTHORIZED."

    $actorBody = @{
        riders = 1
        restaurants = 1
        customers = 2
        near = @{lat = 12.97; lng = 77.59}
        rider_capacity = 2
    } | ConvertTo-Json -Depth 5 -Compress
    $actorResult = Invoke-Api -Method "POST" -Path "/api/eval/actors" `
        -Body $actorBody -ExpectedStatus 0
    if ($remoteMode -and $actorResult.StatusCode -eq 404) {
        $evalError = $actorResult.Content | ConvertFrom-Json
        if ($evalError.error.code -eq "EVAL_DISABLED") {
            $script:remoteEvalUnavailable = $true
            throw "Remote eval hooks are disabled; the requested live flow requires eval actors"
        }
    }
    if ($actorResult.StatusCode -ne 200) {
        throw "Eval actor endpoint returned HTTP $($actorResult.StatusCode), expected 200"
    }
    $actors = $actorResult.Content | ConvertFrom-Json
    if ($actors.riders.Count -ne 1 -or $actors.restaurants.Count -ne 1 -or
        $actors.customers.Count -ne 2) {
        throw "Eval actor endpoint returned unexpected actor counts"
    }
    Add-Check -Name "Eval actors created" -Result "PASS" `
        -Details "Created one rider, one restaurant and two customers; tokens are not printed."

    $rider = $actors.riders[0]
    $restaurant = $actors.restaurants[0]
    $customerA = $actors.customers[0]
    $customerB = $actors.customers[1]
    Invoke-LocationPing -Rider $rider -Lat 12.9700 -Lng 77.5900

    $orderBody = @{
        restaurant_id = $restaurant.id
        items = @(@{name = "Phase 7 AI support verification"; qty = 1; price = 100})
        delivery_location = @{lat = 12.9850; lng = 77.6150}
    } | ConvertTo-Json -Depth 6 -Compress
    $order = Invoke-JsonApi -Method "POST" -Path "/api/orders" `
        -Token $customerA.token -Body $orderBody `
        -ExtraHeaders @{ "Idempotency-Key" = [guid]::NewGuid().ToString() } `
        -ExpectedStatus 201

    $webhookSecret = $env:PAYMENT_WEBHOOK_SECRET
    if ([string]::IsNullOrWhiteSpace($webhookSecret)) {
        $webhookSecret = Read-LocalEnvValue -Name "PAYMENT_WEBHOOK_SECRET"
    }
    if ([string]::IsNullOrWhiteSpace($webhookSecret)) {
        throw "PAYMENT_WEBHOOK_SECRET is not available for signing the local test payment"
    }
    $payment = New-SignedPayment -OrderId $order.id -Amount ([int]$order.total) `
        -Secret $webhookSecret
    $paymentResult = Invoke-JsonApi -Method "POST" -Path "/api/payments/webhook" `
        -Body $payment.Body -ExtraHeaders @{ "X-Signature" = $payment.Signature } `
        -ExpectedStatus 200
    if ($paymentResult.outcome -ne "APPLIED") {
        throw "Signed test payment did not return APPLIED"
    }
    Add-Check -Name "Customer order created and paid" -Result "PASS" `
        -Details "Created the order for customer A and applied its signed payment webhook."

    Invoke-StageQuestions -Stage "PLACED and paid" -OrderId $order.id `
        -CustomerToken $customerA.token -ExpectedStatus "PLACED"

    $wrongOwnerBody = (@{order_id = $order.id; question = "Where is my order?"} |
        ConvertTo-Json -Compress)
    $wrongOwner = Invoke-Api -Method "POST" -Path "/api/support/ask" `
        -Token $customerB.token -Body $wrongOwnerBody -ExpectedStatus 403
    $wrongOwnerError = $wrongOwner.Content | ConvertFrom-Json
    if ($wrongOwnerError.error.code -ne "FORBIDDEN") {
        throw "Customer B did not receive FORBIDDEN for customer A's order"
    }
    Add-Check -Name "Customer B cannot ask about customer A's order" -Result "PASS" `
        -Details "POST /api/support/ask returns 403 FORBIDDEN."

    $acceptedBody = (@{status = "ACCEPTED"} | ConvertTo-Json -Compress)
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $restaurant.token -Body $acceptedBody -ExpectedStatus 200
    Invoke-StageQuestions -Stage "ACCEPTED" -OrderId $order.id `
        -CustomerToken $customerA.token -ExpectedStatus "ACCEPTED"

    $readyBody = (@{status = "READY"} | ConvertTo-Json -Compress)
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $restaurant.token -Body $readyBody -ExpectedStatus 200
    Invoke-StageQuestions -Stage "READY" -OrderId $order.id `
        -CustomerToken $customerA.token -ExpectedStatus "READY"

    $offer = Wait-ForOffer -Rider $rider -OrderId $order.id
    $null = Invoke-JsonApi -Method "POST" `
        -Path "/api/riders/$($rider.id)/offers/$($offer.offer_id)/accept" `
        -Token $rider.token -ExpectedStatus 200
    Invoke-LocationPing -Rider $rider -Lat 12.9710 -Lng 77.5910
    Invoke-StageQuestions -Stage "Rider assigned with fresh location pings" `
        -OrderId $order.id -CustomerToken $customerA.token -ExpectedStatus "READY"

    $pickedUpBody = (@{status = "PICKED_UP"} | ConvertTo-Json -Compress)
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $rider.token -Body $pickedUpBody -ExpectedStatus 200
    Invoke-LocationPing -Rider $rider -Lat 12.9750 -Lng 77.5960
    Invoke-StageQuestions -Stage "PICKED_UP" -OrderId $order.id `
        -CustomerToken $customerA.token -ExpectedStatus "PICKED_UP"
} catch {
    if (-not $script:remoteEvalUnavailable) {
        $script:failure = $_.Exception.Message
    }
} finally {
    if ($script:localEvalEnabled) {
        $env:EVAL_HOOKS_ENABLED = "false"
        try {
            Invoke-Compose -ComposeArgs @("up", "-d", "--force-recreate", "app")
            Wait-ForHealth
            $disabled = Invoke-Api -Method "POST" -Path "/api/eval/actors" `
                -Body '{"riders":0,"restaurants":0,"customers":0,"near":{"lat":12.97,"lng":77.59},"rider_capacity":1}' `
                -ExpectedStatus 0
            if ($disabled.StatusCode -ne 404) {
                throw "Eval actor endpoint returned HTTP $($disabled.StatusCode), expected 404"
            }
            $disabledBody = $disabled.Content | ConvertFrom-Json
            if ($disabledBody.error.code -ne "EVAL_DISABLED") {
                throw "Eval actor endpoint did not return EVAL_DISABLED"
            }
            Add-Check -Name "Eval hooks disabled again" -Result "PASS" `
                -Details "Recreated local app with eval disabled; endpoint returns 404 EVAL_DISABLED."
        } catch {
            $script:disableFailure = $_.Exception.Message
            Add-Check -Name "Eval hooks disabled again" -Result "FAIL" `
                -Details $script:disableFailure
        }
    } elseif ($remoteMode) {
        Add-Check -Name "Remote eval-hook reset" -Result "SKIPPED" `
            -Details "Remote deployment configuration is not changed by this script; disable eval hooks in its environment after a remote run."
    }
}

if ($script:remoteEvalUnavailable) {
    Add-Check -Name "Eval-dependent support flow" -Result "SKIPPED" `
        -Details "Remote eval hooks are disabled; no actors or test orders were created."
} elseif ($null -ne $script:failure) {
    Add-Check -Name "Live support flow completed" -Result "FAIL" -Details $script:failure
}

foreach ($check in $script:checks) {
    Write-Output ("{0}: {1} - {2}" -f $check.Result, $check.Name, $check.Details)
}
$passedCount = @($script:checks | Where-Object { $_.Result -eq "PASS" }).Count
$failedCount = @($script:checks | Where-Object { $_.Result -eq "FAIL" }).Count
$skippedCount = @($script:checks | Where-Object { $_.Result -eq "SKIPPED" }).Count
Write-Output ("Summary: {0} passed, {1} failed, {2} skipped." -f `
    $passedCount, $failedCount, $skippedCount)
if ($remoteMode) {
    Write-Output "INFO: Remote deployment configuration was not changed; eval-hook reset is the operator's responsibility."
} else {
    Write-Output "INFO: Local Compose was used; no Docker volume was removed. Tokens and API keys were not printed."
}
if ($failedCount -gt 0 -or $null -ne $script:failure -or
    $null -ne $script:disableFailure) {
    exit 1
}
