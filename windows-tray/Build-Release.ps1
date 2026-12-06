[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$release = Join-Path $repository '.local\PocketFitRemote-Release'
$tools = Join-Path $repository '.local\wix'
$wix = Join-Path $tools 'wix.exe'

if (-not (Test-Path -LiteralPath $wix)) {
    dotnet tool install --tool-path $tools wix --version 4.0.6
    if ($LASTEXITCODE) { throw 'WiX install failed.' }
}

$project = Join-Path $PSScriptRoot 'PocketFitRemote.csproj'
dotnet publish $project -c Release -r win-x64 --self-contained true `
    -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o $release
if ($LASTEXITCODE) { throw 'Windows app publish failed.' }

$executable = Join-Path $release 'PocketFitRemote.exe'
$installer = Join-Path $release 'PocketFitRemote-x64.msi'
$manifest = Join-Path $PSScriptRoot 'PocketFitRemote.wxs'
$previousRollForward = $env:DOTNET_ROLL_FORWARD
try {
    $env:DOTNET_ROLL_FORWARD = 'Major'
    & $wix build -arch x64 -d "AppExe=$executable" -out $installer $manifest
    if ($LASTEXITCODE) { throw 'Windows installer build failed.' }
} finally {
    $env:DOTNET_ROLL_FORWARD = $previousRollForward
}
