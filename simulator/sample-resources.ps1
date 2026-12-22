param([int]$DailyTarget = 50000, [int]$MaxMinutes = 10)

$started = Get-Date
$output = Join-Path 'reports' ('resources-' + $started.ToString('yyyyMMdd-HHmmss') + '.csv')
$containers = @(docker compose ps -q backend postgres redis rabbit)
if ($LASTEXITCODE -ne 0 -or $containers.Count -ne 4) { throw 'Expected four running Compose services' }
New-Item -ItemType Directory -Path reports -Force | Out-Null
do {
    $utc = [DateTimeOffset]::UtcNow.ToString('o')
    $samples = docker stats --no-stream --format '{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}' @containers
    if ($LASTEXITCODE -ne 0) { throw 'Docker stats failed' }
    foreach ($sample in $samples) {
        $fields = $sample.Split('|')
        [pscustomobject]@{
            utc = $utc
            service = $fields[0]
            cpu_percent = $fields[1].TrimEnd('%')
            memory = $fields[2]
        } | Export-Csv -LiteralPath $output -Append
    }
    Start-Sleep -Seconds 12
    $complete = Get-ChildItem reports -Filter "load-$DailyTarget-*.json" | Where-Object LastWriteTime -ge $started
} while (-not $complete -and (Get-Date) -lt $started.AddMinutes($MaxMinutes))
Write-Output $output
