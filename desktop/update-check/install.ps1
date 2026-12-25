# Installs an .msi for this account, as a double click does, without its windows.
param([Parameter(Mandatory)][string]$Msi)
$ErrorActionPreference = "Stop"
$log = Join-Path $env:RUNNER_TEMP "msi.log"
$p = Start-Process msiexec -ArgumentList "/i", "`"$((Resolve-Path $Msi).Path)`"", "/qn", "/l*v", "`"$log`"" -Wait -PassThru
if ($p.ExitCode -ne 0) { Get-Content $log -Tail 80; throw "msiexec: $($p.ExitCode)" }
if (-not (Test-Path "$env:LOCALAPPDATA\ProgramsVulti\Vulti.exe")) { Get-Content $log -Tail 80; throw "Vulti.exe is not there" }
