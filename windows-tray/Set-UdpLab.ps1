[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $HostExe,
    [Parameter(Mandatory)] [ValidateSet('Off','Large','Burst','LargeBurst','Spread')] [string] $Mode
)
$ErrorActionPreference = 'Stop'
$exe = Get-Item -LiteralPath $HostExe
if ($exe.PSIsContainer -or $exe.Name -ne 'PocketFitRemote.exe') { throw 'Specify the running PocketFitRemote.exe path.' }
$dir = $exe.DirectoryName
foreach ($name in 'Large','Burst','LargeBurst','Spread') {
    $path = Join-Path $dir "udp-$name.flag"
    if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
}
if ($Mode -ne 'Off') {
    New-Item -Path (Join-Path $dir "udp-$Mode.flag") -ItemType File | Out-Null
}
Write-Host "UDP lab: $Mode ($dir). Reconnect and check worker.log."
