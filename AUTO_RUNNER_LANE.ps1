# V2 rollout is opt-in. Never stop a running task or change the V1 schedule here.
param(
    [ValidateSet('Check','Activate','Tick','Drain','Resume','Rollback','Status')]
    [string]$Action = 'Status',
    [switch]$PrivateDriveConfirmed
)
$ErrorActionPreference = 'Stop'
$old = 'LANE Auto Runner V1'
$name = 'LANE Auto Runner V2'
$core = Join-Path $PSScriptRoot 'tools\autorunner\v2\main.py'
$homeV2 = Join-Path $PSScriptRoot '.autorunner\v2'
$drain = Join-Path $homeV2 'drain'
$env:PYTHONUTF8 = '1'
$env:Path = "$env:USERPROFILE\.local\bin;$env:APPDATA\npm;$env:ProgramFiles\Git\cmd;$env:ProgramFiles\Git\bin;$env:LOCALAPPDATA\Android\Sdk\platform-tools;$env:Path"
$python = (Get-Command python.exe).Source
function Invoke-V2Core([string]$Mode) {
    & $python -B $core $Mode
    if ($LASTEXITCODE -ne 0) { throw "V2 $Mode failed ($LASTEXITCODE)" }
}
if ($Action -eq 'Status') { Invoke-V2Core once; return }
if ($Action -eq 'Check') { Invoke-V2Core check; return }
$legacy = Get-ScheduledTask -TaskName $old -ErrorAction SilentlyContinue
if ($legacy -and $legacy.State -ne 'Disabled') { throw 'V1 must be idle and disabled first' }
$env:EVCARHUD_V2_LAUNCH = 'scheduler'
$task = Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
switch ($Action) {
    'Activate' {
        if ($task -or !$PrivateDriveConfirmed) { throw 'Check V2 task and confirm private My Drive folder' }
        Invoke-V2Core check
        $user = "$env:USERDOMAIN\$env:USERNAME"
        $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
        $onLogon = New-ScheduledTaskTrigger -AtLogOn -User $user
        $onLogon.Delay = 'PT2M'
        $retry = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(2) -RepetitionInterval (New-TimeSpan -Minutes 2)
        $settings = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -StartWhenAvailable -AllowStartIfOnBatteries `
            -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -Disable
        $ps = (Get-Command powershell.exe).Source
        $arg = "-NoProfile -NonInteractive -WindowStyle Hidden -File `"$PSCommandPath`" -Action Tick"
        $exec = New-ScheduledTaskAction -Execute $ps -Argument $arg -WorkingDirectory $PSScriptRoot
        Register-ScheduledTask -TaskName $name -Action $exec -Principal $principal -Trigger @($onLogon,$retry) -Settings $settings | Out-Null
        try { Invoke-V2Core migrate }
        catch {
            Unregister-ScheduledTask -TaskName $name -Confirm:$false
            throw
        }
        Enable-ScheduledTask -TaskName $name | Out-Null
        Start-ScheduledTask -TaskName $name
    }
    'Tick' {
        if (!$task -or $task.State -eq 'Disabled') { throw 'V2 disabled' }
        Invoke-V2Core serve
    }
    'Drain' {
        if (!$task) { throw 'V2 missing' }
        New-Item -Path $drain -ItemType File -Force | Out-Null
    }
    'Resume' {
        if (!$task -or $task.State -eq 'Running') { throw 'Check task state' }
        if (Test-Path -LiteralPath $drain) { Remove-Item -LiteralPath $drain }
        Enable-ScheduledTask -TaskName $name | Out-Null
        Start-ScheduledTask -TaskName $name
    }
    'Rollback' {
        if (!$task -or $task.State -eq 'Running' -or !(Test-Path -LiteralPath $drain)) { throw 'Drain V2 and wait first' }
        Disable-ScheduledTask -TaskName $name | Out-Null
        Invoke-V2Core export
        Unregister-ScheduledTask -TaskName $name -Confirm:$false
        Write-Output 'V2 exported. Review before manually enabling V1.'
    }
}
