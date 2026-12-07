[CmdletBinding()]
param(
    [string]$NvencIncludeDir,
    [string]$Zig = 'zig'
)

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$releaseName = if ($NvencIncludeDir) { 'PocketFitRemote-Subframe-Release' } else { 'PocketFitRemote-Release' }
$release = Join-Path $repository (Join-Path '.local' $releaseName)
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
$wixArgs = @('build', '-arch', 'x64', '-d', "AppExe=$executable", '-out', $installer)
if ($NvencIncludeDir) {
    $include = (Resolve-Path -LiteralPath $NvencIncludeDir).Path
    if (!(Test-Path -LiteralPath (Join-Path $include 'nvEncodeAPI.h') -PathType Leaf)) {
        throw 'nvEncodeAPI.h was not found in NvencIncludeDir.'
    }
    $helper = Join-Path $release 'PocketFitNvenc.exe'
    $source = Join-Path $repository 'windows-host\nvenc-subframe\main.cpp'
    & $Zig c++ -target x86_64-windows-gnu -std=c++20 -O2 -I $include $source -o $helper -ld3d11 -ldxgi -luuid
    if ($LASTEXITCODE) { throw 'NVENC subframe helper build failed.' }
    $wixArgs += @('-d', "NvencExe=$helper")
}
$previousRollForward = $env:DOTNET_ROLL_FORWARD
try {
    $env:DOTNET_ROLL_FORWARD = 'Major'
    & $wix @wixArgs $manifest
    if ($LASTEXITCODE) { throw 'Windows installer build failed.' }
} finally {
    $env:DOTNET_ROLL_FORWARD = $previousRollForward
}
