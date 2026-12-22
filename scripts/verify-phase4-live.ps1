$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Net.Http

$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot
$baseUrl = "http://localhost:8080"
$paymentSecret = $null
$failure = $null
$disableFailure = $null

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
            $lastError = $_.Exception.Message
        }
        Start-Sleep -Seconds 2
    }
    throw "Application health did not become UP within $TimeoutSeconds seconds: $lastError"
}

function Invoke-MySqlScalar {
    param([string]$Sql)

    $output = $Sql | & docker compose exec -T mysql sh -c `
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot tomato --batch --skip-column-names' 2>$null
    if ($LASTEXITCODE -ne 0) {
        throw "MySQL verification query failed with exit code $LASTEXITCODE"
    }
    return (($output -join "`n").Trim())
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token,
        [string]$Body,
        [hashtable]$ExtraHeaders,
        [int]$ExpectedStatus = 200
    )

    $headers = @{}
    if (-not [string]::IsNullOrWhiteSpace($Token)) {
        $headers["Authorization"] = "Bearer $Token"
    }
    if ($null -ne $ExtraHeaders) {
        foreach ($name in $ExtraHeaders.Keys) {
            $headers[$name] = $ExtraHeaders[$name]
        }
    }

    $client = [System.Net.Http.HttpClient]::new()
    $client.Timeout = [TimeSpan]::FromSeconds(20)
    $httpRequest = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::new($Method),
        "$baseUrl$Path"
    )
    $httpResponse = $null
    $status = 0
    $content = ""
    try {
        foreach ($name in $headers.Keys) {
            $null = $httpRequest.Headers.TryAddWithoutValidation($name, [string]$headers[$name])
        }
        if (-not [string]::IsNullOrEmpty($Body)) {
            $httpRequest.Content = [System.Net.Http.StringContent]::new(
                $Body,
                [System.Text.Encoding]::UTF8,
                "application/json"
            )
        }
        $httpResponse = $client.SendAsync($httpRequest).GetAwaiter().GetResult()
        $status = [int]$httpResponse.StatusCode
        $content = $httpResponse.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    } finally {
        if ($null -ne $httpResponse) {
            $httpResponse.Dispose()
        }
        $httpRequest.Dispose()
        $client.Dispose()
    }

    if ($status -ne $ExpectedStatus) {
        throw "$Method $Path returned HTTP $status; expected $ExpectedStatus. Response: $content"
    }
    if ([string]::IsNullOrWhiteSpace($content)) {
        return $null
    }
    try {
        return ($content | ConvertFrom-Json)
    } catch {
        throw "$Method $Path returned an invalid JSON response"
    }
}

function Write-Pass {
    param([string]$Message)
    Write-Output "PASS: $Message"
}

function Assert-StandardError {
    param(
        $Response,
        [string]$Code,
        [string]$RequestId
    )

    if ($null -eq $Response -or
        $null -eq $Response.error -or
        $Response.error.code -ne $Code -or
        [string]::IsNullOrWhiteSpace($Response.error.message) -or
        $null -eq $Response.error.details -or
        $Response.error.request_id -ne $RequestId) {
        throw "HTTP error response did not match the standard error shape for $Code"
    }
}

function Send-RiderLocation {
    param($Rider)

    $body = (@{lat = 12.97; lng = 77.59} | ConvertTo-Json -Compress)
    $null = Invoke-Api -Method "POST" `
        -Path "/api/riders/$($Rider.id)/location" `
        -Token $Rider.token `
        -Body $body `
        -ExpectedStatus 200
}

function Find-OfferForOrder {
    param([object[]]$Riders, [string]$OrderId)

    foreach ($candidate in $Riders) {
        $response = Invoke-Api -Method "GET" `
            -Path "/api/riders/$($candidate.id)/offers" `
            -Token $candidate.token `
            -ExpectedStatus 200
        foreach ($offer in $response.offers) {
            if ($offer.order_id -eq $OrderId) {
                return @{ Rider = $candidate; Offer = $offer }
            }
        }
    }
    return $null
}

function Wait-ForOffer {
    param([object[]]$Riders, [string]$OrderId, [int]$TimeoutSeconds = 40)

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $offer = Find-OfferForOrder -Riders $Riders -OrderId $OrderId
        if ($null -ne $offer) {
            return $offer
        }
        Start-Sleep -Milliseconds 500
    }
    throw "No rider offer appeared for the order within $TimeoutSeconds seconds"
}

function New-PaidReadyOrder {
    param($Customer, [string]$RestaurantId)

    $requestBody = @{
        restaurant_id = $RestaurantId
        items = @(@{name = "Phase 4 live verification"; qty = 1; price = 100})
        delivery_location = @{lat = 12.97; lng = 77.59}
    } | ConvertTo-Json -Depth 6 -Compress
    $order = Invoke-Api -Method "POST" `
        -Path "/api/orders" `
        -Token $Customer.token `
        -Body $requestBody `
        -ExtraHeaders @{ "Idempotency-Key" = [guid]::NewGuid().ToString() } `
        -ExpectedStatus 201

    $eventId = "phase4-live-" + [guid]::NewGuid().ToString()
    $eventBody = '{"id":"' + $eventId + '","type":"payment.succeeded","data":{"order_id":"' +
        $order.id + '","amount":' + $order.total + '}}'
    $timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $payload = [System.Text.Encoding]::UTF8.GetBytes("$timestamp.$eventBody")
    $hmac = [System.Security.Cryptography.HMACSHA256]::new(
        [System.Text.Encoding]::UTF8.GetBytes($paymentSecret))
    try {
        $digest = $hmac.ComputeHash($payload)
    } finally {
        $hmac.Dispose()
    }
    $hex = ([System.BitConverter]::ToString($digest)).Replace("-", "").ToLowerInvariant()
    $signature = "t=$timestamp,v1=$hex"
    $payment = Invoke-Api -Method "POST" `
        -Path "/api/payments/webhook" `
        -Body $eventBody `
        -ExtraHeaders @{ "X-Signature" = $signature } `
        -ExpectedStatus 200
    if ($payment.outcome -ne "APPLIED") {
        throw "Payment webhook did not return APPLIED"
    }

    $acceptedBody = (@{status = "ACCEPTED"} | ConvertTo-Json -Compress)
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$($order.id)/status" `
        -Token $script:restaurantToken `
        -Body $acceptedBody `
        -ExpectedStatus 200
    $readyBody = (@{status = "READY"} | ConvertTo-Json -Compress)
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$($order.id)/status" `
        -Token $script:restaurantToken `
        -Body $readyBody `
        -ExpectedStatus 200
    return [string]$order.id
}

try {
    if (-not (Test-Path ".env")) {
        throw "Repository .env is missing; create it from .env.example before running this verification"
    }

    # This recreates containers but never removes the named MySQL volume.
    $env:EVAL_HOOKS_ENABLED = "false"
    Invoke-Compose -ComposeArgs @("up", "--build", "--force-recreate", "-d")
    Wait-ForHealth
    Write-Pass "Compose rebuilt and restarted; /health reports database and Redis UP"

    $migration = Invoke-MySqlScalar `
        "SELECT COUNT(*) FROM flyway_schema_history WHERE version='4' AND success=1"
    if ($migration -ne "1") {
        throw "Flyway V4 was not applied successfully"
    }
    $columns = Invoke-MySqlScalar `
        "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='tomato' AND column_name='dispatch_round' AND table_name IN ('orders','offer')"
    if ($columns -ne "2") {
        throw "The V4 dispatch_round columns were not found on both orders and offer"
    }
    Write-Pass "Flyway V4 and both dispatch_round columns are present"

    $env:EVAL_HOOKS_ENABLED = "true"
    Invoke-Compose -ComposeArgs @("up", "-d", "--force-recreate", "app")
    Wait-ForHealth
    $actorRequest = @{
        riders = 2
        restaurants = 1
        customers = 2
        near = @{lat = 12.97; lng = 77.59}
        rider_capacity = 2
    } | ConvertTo-Json -Depth 5 -Compress
    $actors = Invoke-Api -Method "POST" `
        -Path "/api/eval/actors" `
        -Body $actorRequest `
        -ExpectedStatus 200
    if ($actors.riders.Count -ne 2 -or $actors.restaurants.Count -ne 1 -or $actors.customers.Count -ne 2) {
        throw "Eval actor endpoint returned an unexpected actor count"
    }
    Write-Pass "Eval hooks enabled temporarily; HTTP actor creation returned two riders, one restaurant, and two customers"

    $secretOutput = & docker compose exec -T app sh -c 'printf "%s" "$PAYMENT_WEBHOOK_SECRET"'
    if ($LASTEXITCODE -ne 0) {
        throw "Could not read the app's configured webhook secret for local signing"
    }
    $paymentSecret = ($secretOutput -join "").Trim()
    if ([string]::IsNullOrWhiteSpace($paymentSecret)) {
        throw "The app's webhook secret is empty"
    }

    $script:restaurantToken = $actors.restaurants[0].token
    foreach ($riderActor in $actors.riders) {
        Send-RiderLocation -Rider $riderActor
    }
    $missingTokenRequestId = "phase4-missing-token"
    $missingTokenResponse = Invoke-Api -Method "GET" `
        -Path "/api/riders/$($actors.riders[0].id)/offers" `
        -ExtraHeaders @{ "X-Request-ID" = $missingTokenRequestId } `
        -ExpectedStatus 401
    Assert-StandardError -Response $missingTokenResponse `
        -Code "UNAUTHORIZED" -RequestId $missingTokenRequestId
    $wrongOwnerRequestId = "phase4-wrong-rider"
    $wrongOwner = Invoke-Api -Method "GET" `
        -Path "/api/riders/$($actors.riders[0].id)/offers" `
        -Token $actors.riders[1].token `
        -ExtraHeaders @{ "X-Request-ID" = $wrongOwnerRequestId } `
        -ExpectedStatus 403
    Assert-StandardError -Response $wrongOwner `
        -Code "FORBIDDEN" -RequestId $wrongOwnerRequestId
    Write-Pass "Missing authentication and wrong-rider ownership return standard JSON errors over HTTP"

    $mainOrderId = New-PaidReadyOrder `
        -Customer $actors.customers[0] `
        -RestaurantId $actors.restaurants[0].id
    Write-Pass "HTTP order creation, signed payment, ACCEPTED, and READY completed"

    $mainOffer = Wait-ForOffer -Riders $actors.riders -OrderId $mainOrderId
    $null = Invoke-Api -Method "POST" `
        -Path "/api/riders/$($mainOffer.Rider.id)/offers/$($mainOffer.Offer.offer_id)/accept" `
        -Token $mainOffer.Rider.token `
        -ExpectedStatus 200
    $pickedUpBody = (@{status = "PICKED_UP"} | ConvertTo-Json -Compress)
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$mainOrderId/status" `
        -Token $mainOffer.Rider.token `
        -Body $pickedUpBody `
        -ExpectedStatus 200
    $deliveredBody = (@{status = "DELIVERED"} | ConvertTo-Json -Compress)
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$mainOrderId/status" `
        -Token $mainOffer.Rider.token `
        -Body $deliveredBody `
        -ExpectedStatus 200
    Write-Pass "Rider offer accepted; PICKED_UP and DELIVERED completed over HTTP"

    $expiryOrderId = New-PaidReadyOrder `
        -Customer $actors.customers[1] `
        -RestaurantId $actors.restaurants[0].id
    $expiredOffer = Wait-ForOffer -Riders $actors.riders -OrderId $expiryOrderId
    $alternateOffer = $null
    $deadline = (Get-Date).AddSeconds(70)
    $nextLocationPing = (Get-Date).AddSeconds(8)
    while ((Get-Date) -lt $deadline -and $null -eq $alternateOffer) {
        if ((Get-Date) -ge $nextLocationPing) {
            foreach ($riderActor in $actors.riders) {
                Send-RiderLocation -Rider $riderActor
            }
            $nextLocationPing = (Get-Date).AddSeconds(8)
        }
        $candidate = Find-OfferForOrder -Riders $actors.riders -OrderId $expiryOrderId
        if ($null -ne $candidate -and $candidate.Rider.id -ne $expiredOffer.Rider.id) {
            $alternateOffer = $candidate
            break
        }
        Start-Sleep -Milliseconds 750
    }
    if ($null -eq $alternateOffer) {
        throw "The expired offer was not reassigned to the other rider within 70 seconds"
    }
    if ($alternateOffer.Offer.order_id -ne $expiryOrderId) {
        throw "Reassigned offer belongs to a different order"
    }
    Write-Pass "An unaccepted offer expired and the same order was offered to a different rider"

    $lateResponse = Invoke-Api -Method "POST" `
        -Path "/api/riders/$($expiredOffer.Rider.id)/offers/$($expiredOffer.Offer.offer_id)/accept" `
        -Token $expiredOffer.Rider.token `
        -ExpectedStatus 409
    if ($lateResponse.error.code -ne "OFFER_EXPIRED") {
        throw "Late accept returned the wrong error code"
    }
    Write-Pass "Late acceptance returned HTTP 409 OFFER_EXPIRED"

    $null = Invoke-Api -Method "POST" `
        -Path "/api/riders/$($alternateOffer.Rider.id)/offers/$($alternateOffer.Offer.offer_id)/accept" `
        -Token $alternateOffer.Rider.token `
        -ExpectedStatus 200
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$expiryOrderId/status" `
        -Token $alternateOffer.Rider.token `
        -Body $pickedUpBody `
        -ExpectedStatus 200
    $null = Invoke-Api -Method "POST" `
        -Path "/api/orders/$expiryOrderId/status" `
        -Token $alternateOffer.Rider.token `
        -Body $deliveredBody `
        -ExpectedStatus 200

    foreach ($riderActor in $actors.riders) {
        $load = Invoke-MySqlScalar (
            "SELECT CONCAT(current_load, ',', reserved_load) FROM rider WHERE id='" +
            $riderActor.id + "'")
        if ($load -ne "0,0") {
            throw "Rider load after delivery was not zero for rider $($riderActor.id)"
        }
    }
    Write-Pass "Both riders have current_load=0 and reserved_load=0 after delivery"
} catch {
    $failure = $_.Exception.Message
} finally {
    $env:EVAL_HOOKS_ENABLED = "false"
    try {
        Invoke-Compose -ComposeArgs @("up", "-d", "--force-recreate", "app")
        Wait-ForHealth
        $disabled = Invoke-Api -Method "POST" `
            -Path "/api/eval/actors" `
            -Body '{"riders":0,"restaurants":0,"customers":0,"near":{"lat":12.97,"lng":77.59},"rider_capacity":1}' `
            -ExpectedStatus 404
        if ($disabled.error.code -ne "EVAL_DISABLED") {
            throw "Eval hooks did not return EVAL_DISABLED after being turned off"
        }
        Write-Pass "Eval hooks are off again; /api/eval/actors returns 404 EVAL_DISABLED"
    } catch {
        $disableFailure = $_.Exception.Message
    }
}

if ($null -ne $paymentSecret) {
    $paymentSecret = $null
}
if ($null -ne $failure) {
    Write-Output "FAIL: Phase 4 live verification failed: $failure"
    if ($null -ne $disableFailure) {
        Write-Output "FAIL: Additionally, restoring eval hooks to off failed: $disableFailure"
    }
    exit 1
}
if ($null -ne $disableFailure) {
    Write-Output "FAIL: Eval hooks may still be enabled: $disableFailure"
    exit 1
}

Write-Output "Phase 4 live verification passed. No Docker volume was removed."
