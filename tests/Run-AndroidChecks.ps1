[CmdletBinding()]
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$Sdk = $env:ANDROID_HOME,
    [ValidatePattern('^emulator-[0-9]+$')][string]$Emulator,
    [string]$BuildTools = '36.0.0',
    [string]$Ffmpeg = 'ffmpeg'
)

# No Android device is contacted unless a specific emulator is selected.
$ErrorActionPreference = 'Stop'
function Invoke-CheckCommand([string]$Exe, [string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe exited with $LASTEXITCODE" }
}

Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $java = Join-Path $JavaHome 'bin/java.exe'
    $javac = Join-Path $JavaHome 'bin/javac.exe'
    $sources = 'android-client/src/main/java/io/pocketfit/remote'
    $out = '.local/android-checks'
    New-Item -ItemType Directory -Path $out -Force | Out-Null
    $checks = 'ControlSenderCheck', 'HotspotConfigCheck', 'FrameTimingCheck', 'UsbFallbackCheck', 'WakeOnLanCheck', 'VirtualKeyboardGridCheck', 'NetworkProbeCheck','VideoDiagnosticsCheck','PlaybackTraceCheck'
    $files = @('Wire','ControlSender','ControlQueue','HotspotConfig','FrameTiming','UsbFallback','WakeOnLan','VirtualKeyboardGrid','NetworkProbe','VideoDiagnostics','PlaybackTrace') |
        ForEach-Object { "$sources/$_.java" }
    $files += $checks | ForEach-Object { "tests/android/$_.java" }
    Invoke-CheckCommand $javac (@('-encoding','UTF-8','-d',$out) + $files)
    foreach ($check in $checks) {
        Invoke-CheckCommand $java @('-cp',$out,"io.pocketfit.remote.$check")
        Write-Output "$check passed"
    }
    # Only the Android type definitions are required for the offline UDP replay.
    if ($Sdk) {
        $platform = Get-ChildItem "$Sdk/platforms/android-*/android.jar" -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1
        if ($platform) {
            $udp = "$out/udp"
            New-Item -ItemType Directory -Path $udp -Force | Out-Null
            $stubs = Get-ChildItem 'tests/android/udp-stubs/*.java' | ForEach-Object { $_.FullName }
            Invoke-CheckCommand $javac (@('-encoding','UTF-8','-cp',"$out;$($platform.FullName)",'-d',$udp,
                "$sources/H264Subframes.java","$sources/UdpMediaReceiver.java",'tests/android/UdpTailResendCheck.java') + $stubs)
            Invoke-CheckCommand $java @('-cp',"$udp;$out;$($platform.FullName)",'io.pocketfit.remote.UdpTailResendCheck')
        }
    }
    if (!$Emulator) { return }

    # Build assembleDebug and install that APK on the selected emulator first.
    $adb = Join-Path $Sdk 'platform-tools/adb.exe'
    $jar = Join-Path $Sdk 'platforms/android-35/android.jar'
    $classes = 'android-client/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes'
    $path = Invoke-CheckCommand $adb @('-s',$Emulator,'shell','pm','path','io.pocketfit.remote')
    if ($path -notmatch '^package:(/data/app/[A-Za-z0-9_./=~-]+/base\.apk)$') { throw 'Install the debug APK first.' }
    $apk = $Matches[1]
    Invoke-CheckCommand $javac @('-encoding','UTF-8','-cp',"$jar;$classes",'-d',$out,
        'tests/android/DisplayCheck.java','tests/android/MediaOfferCheck.java')
    Invoke-CheckCommand "$Sdk/build-tools/$BuildTools/d8.bat" @('--min-api','28','--lib',$jar,
        '--classpath',$classes,'--output',"$out/display.zip","$out/io/pocketfit/remote/DisplayCheck.class",
        "$out/io/pocketfit/remote/MediaOfferCheck.class")
    Invoke-CheckCommand $Ffmpeg @('-v','error','-y','-f','lavfi','-i','color=c=gray:s=320x180:r=30:d=3',
        '-c:v','libx264','-tune','zerolatency','-g','30','-x264-params','aud=1:scenecut=0','-f','h264',"$out/test.h264")
    $remote = '/data/local/tmp/pocketfit-' + [guid]::NewGuid().ToString('N')
    Invoke-CheckCommand $adb @('-s',$Emulator,'push',"$out/display.zip","$remote.zip")
    Invoke-CheckCommand $adb @('-s',$Emulator,'push',"$out/test.h264","$remote.h264")
    Invoke-CheckCommand $adb @('-s',$Emulator,'shell',"chmod 444 $remote.zip && CLASSPATH=$remote.zip:$apk app_process / io.pocketfit.remote.MediaOfferCheck")
    Invoke-CheckCommand $adb @('-s',$Emulator,'shell',"CLASSPATH=$remote.zip:$apk app_process / io.pocketfit.remote.DisplayCheck $remote.h264")
} finally {
    Pop-Location
}
