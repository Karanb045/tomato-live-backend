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

$script:checks = [ordered]@{
    "Application, MySQL and Redis health" = "PENDING"
    "Snapshot sent immediately on SSE connect" = "PENDING"
    "Payment, ACCEPTED and READY flow/status events" = "PENDING"
    "Dispatch assignment emits location and ETA" = "PENDING"
    "Rider pings change ETA" = "PENDING"
    "SSE events arrive without buffering" = "PENDING"
    "SSE stays open for 60 seconds with heartbeats" = "PENDING"
    "Different customer receives standard 403" = "PENDING"
    "Missing token receives standard 401" = "PENDING"
    "JWTs absent from app logs" = "PENDING"
    "Eval hooks disabled again" = "PENDING"
}
$script:checkDetails = @{}
$script:tokensForLogCheck = [System.Collections.Generic.List[string]]::new()
$script:sseClient = $null
$script:sseRequest = $null
$script:sseResponse = $null
$script:sseReader = $null
$script:ssePendingLine = $null
$script:sseEventName = "message"
$script:sseDataLines = [System.Collections.Generic.List[string]]::new()
$script:failure = $null
$script:disableFailure = $null
$script:remoteEvalUnavailable = $false
$script:maxEventDelaySeconds = 0.0

function Set-Pass {
    param([string]$Name, [string]$Details = "")
    $script:checks[$Name] = "PASS"
    $script:checkDetails[$Name] = $Details
}

function Set-Fail {
    param([string]$Name, [string]$Details)
    $script:checks[$Name] = "FAIL"
    $script:checkDetails[$Name] = $Details
}

function Set-Skipped {
    param([string]$Name, [string]$Details)
    $script:checks[$Name] = "SKIPPED"
    $script:checkDetails[$Name] = $Details
}

function Assert-EventArrivedPromptly {
    param([System.Diagnostics.Stopwatch]$Timer, [string]$EventDescription)
    $Timer.Stop()
    $elapsedSeconds = $Timer.Elapsed.TotalSeconds
    if ($elapsedSeconds -gt 5) {
        throw "$EventDescription took $([Math]::Round($elapsedSeconds, 2)) seconds; possible SSE buffering"
    }
    if ($elapsedSeconds -gt $script:maxEventDelaySeconds) {
        $script:maxEventDelaySeconds = $elapsedSeconds
    }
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
    $lastError = "No health response received"
    while ((Get-Date) -lt $deadline) {
        try {
            $health = Invoke-RestMethod -Uri "$baseUrl/health" -Method Get -TimeoutSec 5
            if ($health.status -eq "UP" -and
                $health.components.database.status -eq "UP" -and
                $health.components.redis.status -eq "UP") {
                return
            }
            $lastError = "Health response did not report database and Redis UP"
        } catch {
            $lastError = "Health endpoint did not respond"
        }
        Start-Sleep -Seconds 2
    }
    throw "Compose health did not become UP within $TimeoutSeconds seconds: $lastError"
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token,
        [string]$Body,
        [hashtable]$ExtraHeaders
    )

    $client = [System.Net.Http.HttpClient]::new()
    $client.Timeout = [TimeSpan]::FromSeconds(30)
    $request = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::new($Method),
        "$baseUrl$Path"
    )
    $response = $null
    try {
        if (-not [string]::IsNullOrWhiteSpace($Token)) {
            $null = $request.Headers.TryAddWithoutValidation("Authorization", "Bearer $Token")
        }
        if ($null -ne $ExtraHeaders) {
            foreach ($name in $ExtraHeaders.Keys) {
                $null = $request.Headers.TryAddWithoutValidation($name, [string]$ExtraHeaders[$name])
            }
        }
        if (-not [string]::IsNullOrEmpty($Body)) {
            $request.Content = [System.Net.Http.StringContent]::new(
                $Body, [System.Text.Encoding]::UTF8, "application/json")
        }
        $response = $client.SendAsync($request).GetAwaiter().GetResult()
        $content = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        return [pscustomobject]@{
            StatusCode = [int]$response.StatusCode
            Content = $content
        }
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
        [int]$ExpectedStatus
    )
    $result = Invoke-Api -Method $Method -Path $Path -Token $Token `
        -Body $Body -ExtraHeaders $ExtraHeaders
    if ($result.StatusCode -ne $ExpectedStatus) {
        throw "$Method $Path returned HTTP $($result.StatusCode), expected $ExpectedStatus"
    }
    if ([string]::IsNullOrWhiteSpace($result.Content)) {
        return $null
    }
    try {
        return ($result.Content | ConvertFrom-Json)
    } catch {
        throw "$Method $Path returned invalid JSON"
    }
}

function Assert-StandardError {
    param($Response, [string]$Code, [string]$RequestId)
    if ($null -eq $Response -or $null -eq $Response.error -or
        $Response.error.code -ne $Code -or
        [string]::IsNullOrWhiteSpace($Response.error.message) -or
        $null -eq $Response.error.details -or
        $Response.error.request_id -ne $RequestId) {
        throw "Error response did not match the standard shape for $Code"
    }
}

function Start-TrackingStream {
    param([string]$OrderId, [string]$Token)
    $encodedToken = [Uri]::EscapeDataString($Token)
    $url = "$baseUrl/api/orders/$OrderId/track?token=$encodedToken"
    $script:sseClient = [System.Net.Http.HttpClient]::new()
    $script:sseClient.Timeout = [System.Threading.Timeout]::InfiniteTimeSpan
    $script:sseRequest = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::Get, $url)
    $null = $script:sseRequest.Headers.Accept.Add(
        [System.Net.Http.Headers.MediaTypeWithQualityHeaderValue]::new("text/event-stream"))
    try {
        $script:sseResponse = $script:sseClient.SendAsync(
            $script:sseRequest,
            [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead
        ).GetAwaiter().GetResult()
    } catch {
        throw "Could not open the authenticated tracking stream"
    } finally {
        $script:sseRequest.Dispose()
        $script:sseRequest = $null
    }
    if ([int]$script:sseResponse.StatusCode -ne 200) {
        throw "Tracking stream returned HTTP $([int]$script:sseResponse.StatusCode)"
    }
    if ($null -eq $script:sseResponse.Content.Headers.ContentType -or
        $script:sseResponse.Content.Headers.ContentType.MediaType -ne "text/event-stream") {
        throw "Tracking response did not use text/event-stream"
    }
    $stream = $script:sseResponse.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
    $script:sseReader = [System.IO.StreamReader]::new($stream, [System.Text.Encoding]::UTF8)
}

function Read-SseFrame {
    param([int]$TimeoutSeconds = 10)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if ($null -eq $script:ssePendingLine) {
            $script:ssePendingLine = $script:sseReader.ReadLineAsync()
        }
        if (-not $script:ssePendingLine.Wait(200)) {
            continue
        }
        $line = $script:ssePendingLine.GetAwaiter().GetResult()
        $script:ssePendingLine = $null
        if ($null -eq $line) {
            throw "Tracking stream closed before the expected event arrived"
        }
        if ($line.StartsWith(":")) {
            if ($line -match "heartbeat") {
                return [pscustomobject]@{ Name = "heartbeat"; Data = $line }
            }
            continue
        }
        if ($line.StartsWith("event:")) {
            $script:sseEventName = $line.Substring(6).Trim()
            continue
        }
        if ($line.StartsWith("data:")) {
            $script:sseDataLines.Add($line.Substring(5).TrimStart())
            continue
        }
        if ($line.Length -eq 0 -and $script:sseDataLines.Count -gt 0) {
            $name = $script:sseEventName
            $data = $script:sseDataLines -join "`n"
            $script:sseEventName = "message"
            $script:sseDataLines.Clear()
            try {
                $payload = $data | ConvertFrom-Json
            } catch {
                throw "Tracking event $name did not contain valid JSON"
            }
            return [pscustomobject]@{ Name = $name; Data = $payload }
        }
    }
    return $null
}

function Wait-SseEvent {
    param([string]$Name, [int]$TimeoutSeconds = 20)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $remaining = [Math]::Max(1, [int]($deadline - (Get-Date)).TotalSeconds)
        $frame = Read-SseFrame -TimeoutSeconds $remaining
        if ($null -eq $frame) {
            break
        }
        if ($frame.Name -eq $Name) {
            return $frame
        }
    }
    throw "Did not receive SSE event '$Name' within $TimeoutSeconds seconds"
}

function Stop-TrackingStream {
    if ($null -ne $script:sseReader) {
        $script:sseReader.Dispose()
        $script:sseReader = $null
    }
    if ($null -ne $script:sseResponse) {
        $script:sseResponse.Dispose()
        $script:sseResponse = $null
    }
    if ($null -ne $script:sseClient) {
        $script:sseClient.Dispose()
        $script:sseClient = $null
    }
}

function Invoke-LocationPing {
    param($Rider, [double]$Lat, [double]$Lng)
    $body = (@{lat = $Lat; lng = $Lng} | ConvertTo-Json -Compress)
    $null = Invoke-JsonApi -Method "POST" `
        -Path "/api/riders/$($Rider.id)/location" `
        -Token $Rider.token -Body $body -ExpectedStatus 200
}

function Wait-ForOffer {
    param($Rider, [string]$OrderId, [int]$TimeoutSeconds = 40)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $offers = Invoke-JsonApi -Method "GET" `
            -Path "/api/riders/$($Rider.id)/offers" `
            -Token $Rider.token -ExpectedStatus 200
        foreach ($offer in $offers.offers) {
            if ($offer.order_id -eq $OrderId) {
                return $offer
            }
        }
        Start-Sleep -Milliseconds 500
    }
    throw "Dispatch did not offer the order to the test rider within $TimeoutSeconds seconds"
}

function New-SignedPayment {
    param([string]$OrderId, [int]$Amount, [string]$Secret)
    $eventId = "phase6-live-" + [guid]::NewGuid().ToString()
    $body = '{"id":"' + $eventId + '","type":"payment.succeeded","data":{"order_id":"' +
        $OrderId + '","amount":' + $Amount + '}}'
    $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $hmac = [System.Security.Cryptography.HMACSHA256]::new(
        [System.Text.Encoding]::UTF8.GetBytes($Secret))
    try {
        $digest = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes("$timestamp.$body"))
    } finally {
        $hmac.Dispose()
    }
    $hex = ([System.BitConverter]::ToString($digest)).Replace("-", "").ToLowerInvariant()
    return [pscustomobject]@{
        Body = $body
        Signature = "t=$timestamp,v1=$hex"
    }
}

try {
    if ($remoteMode) {
        Wait-ForHealth
        Set-Pass "Application, MySQL and Redis health" "Remote /health reports database and Redis UP."
    } else {
        if (-not (Test-Path ".env")) {
            throw "Repository .env is missing; create and configure it before running this local verification"
        }
        $env:EVAL_HOOKS_ENABLED = "true"
        Invoke-Compose -ComposeArgs @("up", "-d", "mysql", "redis")
        Invoke-Compose -ComposeArgs @("up", "--build", "-d", "--force-recreate", "app")
        Wait-ForHealth
        Set-Pass "Application, MySQL and Redis health" "Local Compose reports database and Redis UP."
    }

    $missingRequestId = "phase6-missing-token"
    $missingResponse = Invoke-Api -Method "GET" `
        -Path "/api/orders/00000000-0000-0000-0000-000000000001/track" `
        -ExtraHeaders @{ "X-Request-ID" = $missingRequestId }
    if ($missingResponse.StatusCode -ne 401) {
        throw "Tracking without a token returned HTTP $($missingResponse.StatusCode), expected 401"
    }
    $missingBody = $missingResponse.Content | ConvertFrom-Json
    Assert-StandardError -Response $missingBody -Code "UNAUTHORIZED" -RequestId $missingRequestId
    Set-Pass "Missing token receives standard 401" "HTTP 401 with UNAUTHORIZED and request_id."

    $actorBody = @{
        riders = 1
        restaurants = 1
        customers = 2
        near = @{lat = 12.97; lng = 77.59}
        rider_capacity = 2
    } | ConvertTo-Json -Depth 5 -Compress
    $actorResult = Invoke-Api -Method "POST" -Path "/api/eval/actors" -Body $actorBody
    if ($remoteMode -and $actorResult.StatusCode -eq 404) {
        try {
            $evalError = $actorResult.Content | ConvertFrom-Json
            if ($evalError.error.code -eq "EVAL_DISABLED") {
                $script:remoteEvalUnavailable = $true
                throw "Remote eval hooks are disabled; actor-dependent checks cannot run"
            }
        } catch {
            if ($script:remoteEvalUnavailable) { throw }
        }
    }
    if ($actorResult.StatusCode -ne 200) {
        throw "Eval actor endpoint returned HTTP $($actorResult.StatusCode)"
    }
    $actors = $actorResult.Content | ConvertFrom-Json
    if ($actors.riders.Count -ne 1 -or $actors.restaurants.Count -ne 1 -or
        $actors.customers.Count -ne 2) {
        throw "Eval endpoint returned unexpected actor counts"
    }
    foreach ($token in @(
        $actors.customers[0].token, $actors.customers[1].token,
        $actors.restaurants[0].token, $actors.riders[0].token)) {
        $script:tokensForLogCheck.Add([string]$token)
    }

    $restaurant = $actors.restaurants[0]
    $customer = $actors.customers[0]
    $otherCustomer = $actors.customers[1]
    $rider = $actors.riders[0]
    Invoke-LocationPing -Rider $rider -Lat 12.9700 -Lng 77.5900

    $orderBody = @{
        restaurant_id = $restaurant.id
        items = @(@{name = "Phase 6 live tracking check"; qty = 1; price = 100})
        delivery_location = @{lat = 12.9850; lng = 77.6150}
    } | ConvertTo-Json -Depth 6 -Compress
    $order = Invoke-JsonApi -Method "POST" -Path "/api/orders" -Token $customer.token `
        -Body $orderBody -ExtraHeaders @{ "Idempotency-Key" = [guid]::NewGuid().ToString() } `
        -ExpectedStatus 201

    $wrongOwnerRequestId = "phase6-wrong-customer"
    $wrongOwner = Invoke-Api -Method "GET" -Path "/api/orders/$($order.id)/track" `
        -Token $otherCustomer.token -ExtraHeaders @{ "X-Request-ID" = $wrongOwnerRequestId }
    if ($wrongOwner.StatusCode -ne 403) {
        throw "Other customer tracking returned HTTP $($wrongOwner.StatusCode), expected 403"
    }
    $wrongOwnerBody = $wrongOwner.Content | ConvertFrom-Json
    Assert-StandardError -Response $wrongOwnerBody -Code "FORBIDDEN" -RequestId $wrongOwnerRequestId
    Set-Pass "Different customer receives standard 403" "HTTP 403 with FORBIDDEN and request_id."

    $snapshotTimer = [System.Diagnostics.Stopwatch]::StartNew()
    Start-TrackingStream -OrderId $order.id -Token $customer.token
    $snapshot = Wait-SseEvent -Name "snapshot" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $snapshotTimer -EventDescription "Initial snapshot"
    if ($snapshot.Data.order_id -ne $order.id -or $snapshot.Data.status -ne "PLACED") {
        throw "Initial tracking snapshot did not contain this PLACED order"
    }
    Set-Pass "Snapshot sent immediately on SSE connect" "Received snapshot with status PLACED."

    if ($remoteMode) {
        $webhookSecret = $env:PAYMENT_WEBHOOK_SECRET
        if ([string]::IsNullOrWhiteSpace($webhookSecret)) {
            $webhookSecret = Read-LocalEnvValue -Name "PAYMENT_WEBHOOK_SECRET"
        }
    } else {
        $secretOutput = & docker compose exec -T app sh -c 'printf "%s" "$PAYMENT_WEBHOOK_SECRET"'
        if ($LASTEXITCODE -ne 0) {
            throw "Could not obtain the configured webhook key for local signing"
        }
        $webhookSecret = ($secretOutput -join "").Trim()
    }
    if ([string]::IsNullOrWhiteSpace($webhookSecret)) {
        throw "Configured webhook key is missing"
    }
    $payment = New-SignedPayment -OrderId $order.id -Amount ([int]$order.total) -Secret $webhookSecret
    $paymentResponse = Invoke-JsonApi -Method "POST" -Path "/api/payments/webhook" `
        -Body $payment.Body -ExtraHeaders @{ "X-Signature" = $payment.Signature } `
        -ExpectedStatus 200
    if ($paymentResponse.outcome -ne "APPLIED") {
        throw "Signed payment did not return APPLIED"
    }

    $acceptedBody = (@{status = "ACCEPTED"} | ConvertTo-Json -Compress)
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $restaurant.token -Body $acceptedBody -ExpectedStatus 200
    $acceptedEvent = Wait-SseEvent -Name "status" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "ACCEPTED status event"
    if ($acceptedEvent.Data.status -ne "ACCEPTED") {
        throw "Tracking status event was not ACCEPTED after payment"
    }

    $readyBody = (@{status = "READY"} | ConvertTo-Json -Compress)
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $restaurant.token -Body $readyBody -ExpectedStatus 200
    $readyEvent = Wait-SseEvent -Name "status" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "READY status event"
    if ($readyEvent.Data.status -ne "READY") {
        throw "Tracking status event was not READY"
    }
    Set-Pass "Payment, ACCEPTED and READY flow/status events" "Signed payment applied; ACCEPTED and READY events received."

    $offer = Wait-ForOffer -Rider $rider -OrderId $order.id
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $null = Invoke-JsonApi -Method "POST" `
        -Path "/api/riders/$($rider.id)/offers/$($offer.offer_id)/accept" `
        -Token $rider.token -ExpectedStatus 200
    $assignedLocation = Wait-SseEvent -Name "location" -TimeoutSeconds 10
    $assignedEta = Wait-SseEvent -Name "eta" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "Dispatch location and ETA events"
    if ($assignedLocation.Data.order_id -ne $order.id -or
        $null -eq $assignedEta.Data.PSObject.Properties["eta_seconds"]) {
        throw "Dispatch assignment did not publish location and ETA for this order"
    }
    Set-Pass "Dispatch assignment emits location and ETA" "Rider accepted the offer; assignment location and ETA arrived."

    $pickedUpBody = (@{status = "PICKED_UP"} | ConvertTo-Json -Compress)
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $rider.token -Body $pickedUpBody -ExpectedStatus 200
    $pickedUpEvent = Wait-SseEvent -Name "status" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "PICKED_UP status event"
    if ($pickedUpEvent.Data.status -ne "PICKED_UP") {
        throw "Tracking status event was not PICKED_UP"
    }

    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    Invoke-LocationPing -Rider $rider -Lat 12.9700 -Lng 77.5900
    $null = Wait-SseEvent -Name "location" -TimeoutSeconds 10
    $baselineEta = Wait-SseEvent -Name "eta" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "Baseline rider ping events"
    $baselineSeconds = [int]$baselineEta.Data.eta_seconds
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    Invoke-LocationPing -Rider $rider -Lat 12.9000 -Lng 77.5000
    $farLocation = Wait-SseEvent -Name "location" -TimeoutSeconds 10
    $farEta = Wait-SseEvent -Name "eta" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "Distant rider ping events"
    $farSeconds = [int]$farEta.Data.eta_seconds
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    Invoke-LocationPing -Rider $rider -Lat 12.9840 -Lng 77.6140
    $closeLocation = Wait-SseEvent -Name "location" -TimeoutSeconds 10
    $closeEta = Wait-SseEvent -Name "eta" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "Near-destination rider ping events"
    $closeSeconds = [int]$closeEta.Data.eta_seconds
    if ($farLocation.Data.lat -ne 12.9 -or
        $baselineSeconds -eq $farSeconds -or $farSeconds -eq $closeSeconds -or
        $closeSeconds -ge $farSeconds) {
        throw "ETA did not change consistently as rider locations moved"
    }
    Set-Pass "Rider pings change ETA" `
        "ETA seconds changed with rider movement ($baselineSeconds -> $farSeconds -> $closeSeconds)."
    Set-Pass "SSE events arrive without buffering" `
        "Snapshot, status, dispatch, location and ETA updates arrived in <=5 seconds (maximum $([Math]::Round($script:maxEventDelaySeconds, 2)) seconds)."

    $quietWatch = [System.Diagnostics.Stopwatch]::StartNew()
    $heartbeatCount = 0
    while ($quietWatch.Elapsed.TotalSeconds -lt 60) {
        $remainingSeconds = [Math]::Ceiling(60 - $quietWatch.Elapsed.TotalSeconds)
        $frame = Read-SseFrame -TimeoutSeconds ([Math]::Min(20, [int]$remainingSeconds + 2))
        if ($null -ne $frame -and $frame.Name -eq "heartbeat") {
            $heartbeatCount++
        }
    }
    $quietWatch.Stop()
    if ($heartbeatCount -lt 3) {
        throw "Only $heartbeatCount heartbeat(s) arrived during the 60-second quiet period"
    }
    Set-Pass "SSE stays open for 60 seconds with heartbeats" `
        "Stream stayed open for 60 quiet seconds and received $heartbeatCount heartbeat(s)."

    $deliveredBody = (@{status = "DELIVERED"} | ConvertTo-Json -Compress)
    $eventTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $null = Invoke-JsonApi -Method "POST" -Path "/api/orders/$($order.id)/status" `
        -Token $rider.token -Body $deliveredBody -ExpectedStatus 200
    $deliveredEvent = Wait-SseEvent -Name "status" -TimeoutSeconds 10
    Assert-EventArrivedPromptly -Timer $eventTimer -EventDescription "DELIVERED status event"
    if ($deliveredEvent.Data.status -ne "DELIVERED") {
        throw "Final tracking status event was not DELIVERED"
    }
} catch {
    if (-not $script:remoteEvalUnavailable) {
        $script:failure = $_.Exception.Message
    }
} finally {
    Stop-TrackingStream
    if ($remoteMode) {
        Set-Skipped "Eval hooks disabled again" "Remote eval configuration was not changed by this check."
    } else {
        $env:EVAL_HOOKS_ENABLED = "false"
        try {
            Invoke-Compose -ComposeArgs @("up", "-d", "--force-recreate", "app")
            Wait-ForHealth
            $disabled = Invoke-Api -Method "POST" -Path "/api/eval/actors" `
                -Body '{"riders":0,"restaurants":0,"customers":0,"near":{"lat":12.97,"lng":77.59},"rider_capacity":1}'
            if ($disabled.StatusCode -ne 404) {
                throw "Eval actor endpoint returned HTTP $($disabled.StatusCode), expected 404"
            }
            $disabledBody = $disabled.Content | ConvertFrom-Json
            if ($disabledBody.error.code -ne "EVAL_DISABLED") {
                throw "Eval actor endpoint did not return EVAL_DISABLED"
            }
            Set-Pass "Eval hooks disabled again" "App was recreated with eval disabled; endpoint returns 404 EVAL_DISABLED."
        } catch {
            $script:disableFailure = $_.Exception.Message
            Set-Fail "Eval hooks disabled again" $script:disableFailure
        }
    }
}

if ($remoteMode) {
    Set-Skipped "JWTs absent from app logs" "Remote container logs are not accessed by this verification."
} elseif ($null -ne $script:tokensForLogCheck -and $script:tokensForLogCheck.Count -gt 0) {
    try {
        $logs = & docker compose logs --no-color app 2>$null
        if ($LASTEXITCODE -ne 0) {
            throw "Could not inspect local app logs"
        }
        $logText = $logs -join "`n"
        foreach ($token in $script:tokensForLogCheck) {
            if ($logText.Contains($token)) {
                throw "A generated JWT was found in the app logs"
            }
        }
        Set-Pass "JWTs absent from app logs" "Scanned local app logs for every generated test JWT."
    } catch {
        Set-Fail "JWTs absent from app logs" $_.Exception.Message
    }
} else {
    Set-Fail "JWTs absent from app logs" "No eval JWTs were generated; log check could not run."
}

if ($script:remoteEvalUnavailable) {
    foreach ($name in $script:checks.Keys) {
        if ($script:checks[$name] -eq "PENDING") {
            Set-Skipped -Name $name -Details "Remote eval hooks are disabled; the check requires eval actors."
        }
    }
} elseif ($null -ne $script:failure) {
    foreach ($name in $script:checks.Keys) {
        if ($script:checks[$name] -eq "PENDING") {
            Set-Fail -Name $name -Details "Not completed because the live flow stopped early."
        }
    }
}

foreach ($name in $script:checks.Keys) {
    $details = $script:checkDetails[$name]
    if ([string]::IsNullOrWhiteSpace($details)) {
        $details = "No details"
    }
    Write-Output ($script:checks[$name] + ": " + $name + " - " + $details)
}
if ($null -ne $script:failure) {
    Write-Output "FAIL: Tracking live flow stopped: $script:failure"
}
if ($null -ne $script:disableFailure) {
    Write-Output "FAIL: Eval hooks may still be enabled: $script:disableFailure"
}
$failedCount = @($script:checks.Values | Where-Object { $_ -eq "FAIL" }).Count
$passedCount = @($script:checks.Values | Where-Object { $_ -eq "PASS" }).Count
Write-Output ("Summary: {0} passed, {1} failed." -f $passedCount, $failedCount)
if ($remoteMode) {
    Write-Output "INFO: Remote configuration was not changed; Docker and app logs were not accessed."
} else {
    Write-Output "INFO: Local Compose was used; no Docker volume was removed."
}
if ($failedCount -gt 0 -or $null -ne $script:failure -or $null -ne $script:disableFailure) {
    exit 1
}
