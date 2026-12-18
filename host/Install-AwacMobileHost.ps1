[CmdletBinding()]
param([switch]$VerifyRestart)

$ErrorActionPreference = 'Stop'
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run this installer in an elevated PowerShell session under the AWAC Windows account.'
}

$taskName = 'AWAC-Mobile-Web'
$installDir = Join-Path $env:ProgramFiles 'AWAC\Mobile'
$executable = Join-Path $installDir 'awac-mobile-host.exe'
$resultPath = Join-Path $installDir 'install-result.json'
$build = Join-Path $PSScriptRoot 'target\release\awac-mobile-host.exe'
$key = Join-Path $env:LOCALAPPDATA 'AWAC\Mobile\access-key.txt'
$desktop = Get-Process AWAC -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Path
if (!$desktop) { throw 'Start the installed AWAC desktop app before installing the mobile host.' }
$bridge = Join-Path (Split-Path $desktop -Parent) 'Client'
$pins = @{
    'bridge.py'   = 'C19B4DD1C04EC95A4AF078E9C2F45B4583055F480F347954022A0772076D55E7'
    'win_pipe.py' = '1A25C832A67CDE85A3BDB695281FB437BEFFA108569C9FEC7978F18DE94630E7'
}
foreach ($file in $pins.Keys) {
    if ((Get-FileHash -LiteralPath (Join-Path $bridge $file)).Hash -ne $pins[$file]) {
        throw "The installed AWAC $file does not match the reviewed bridge version."
    }
}
if (!(Test-Path -LiteralPath $build -PathType Leaf)) { throw 'Build the release executable first.' }
if (!(Test-Path -LiteralPath $key -PathType Leaf)) { throw 'The existing AWAC mobile access key is missing.' }

function Wait-AwacHost([int]$Seconds) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        $listener = Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort 28895 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($listener) {
            $process = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
            if ($process.Path -eq $executable -and $process.MainWindowHandle -eq 0) { return $process }
        }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw 'The windowless AWAC Rust host did not start.'
}

$oldTask = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
$oldXml = if ($oldTask) { Export-ScheduledTask -TaskName $taskName }
$oldRunning = $oldTask.State -eq 'Running'
New-Item -ItemType Directory -Path $installDir -Force | Out-Null
if ((Get-Item -LiteralPath $installDir).Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
    throw 'The protected AWAC install directory must be a real directory.'
}

try {
    if ($oldRunning) {
        Stop-ScheduledTask -TaskName $taskName
        $deadline = [DateTime]::UtcNow.AddSeconds(12)
        do {
            Start-Sleep -Milliseconds 300
            $listener = Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort 28895 -State Listen -ErrorAction SilentlyContinue
        } while ($listener -and [DateTime]::UtcNow -lt $deadline)
        if ($listener) { throw 'The old mobile host still owns port 28895.' }
    }

    Copy-Item -LiteralPath $build -Destination $executable -Force
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'dashboard.html') -Destination $installDir -Force
    foreach ($file in $pins.Keys) {
        Copy-Item -LiteralPath (Join-Path $bridge $file) -Destination $installDir -Force
        if ((Get-FileHash -LiteralPath (Join-Path $installDir $file)).Hash -ne $pins[$file]) {
            throw "Installed $file does not match the reviewed bridge version."
        }
    }

    $action = New-ScheduledTaskAction -Execute $executable -WorkingDirectory $installDir
    $logon = New-ScheduledTaskTrigger -AtLogOn -User $identity.Name
    $watchdog = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 1)
    $taskUser = New-ScheduledTaskPrincipal -UserId $identity.Name -LogonType Interactive -RunLevel Highest
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName $taskName -Action $action -Trigger @($logon, $watchdog) -Principal $taskUser -Settings $settings -Force | Out-Null
    Start-ScheduledTask -TaskName $taskName
    $process = Wait-AwacHost 18
    $originalId = $process.Id
    if ($VerifyRestart) {
        Stop-Process -Id $originalId -Force
        $process = Wait-AwacHost 80
        if ($originalId -eq $process.Id) { throw 'Task Scheduler did not replace the stopped host.' }
    }
    @{
        Installed = $true
        RecoveryVerified = [bool]$VerifyRestart
        FirstProcess = $originalId
        CurrentProcess = $process.Id
        WorkingSetBytes = $process.WorkingSet64
    } | ConvertTo-Json | Set-Content -LiteralPath $resultPath -Encoding UTF8
} catch {
    @{ Installed = $false; Error = $_.Exception.Message } |
        ConvertTo-Json | Set-Content -LiteralPath $resultPath -Encoding UTF8
    if ($oldXml) {
        Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
        Register-ScheduledTask -TaskName $taskName -Xml $oldXml -Force | Out-Null
        if ($oldRunning) { Start-ScheduledTask -TaskName $taskName }
    }
    throw
}
