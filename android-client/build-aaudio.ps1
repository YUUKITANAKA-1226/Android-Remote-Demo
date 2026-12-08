[CmdletBinding()]
param(
    [string]$Zig = 'zig',
    [string]$JdkIncludeDir
)

$ErrorActionPreference = 'Stop'

if (-not $JdkIncludeDir) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'include\jni.h'))) {
        $JdkIncludeDir = Join-Path $env:JAVA_HOME 'include'
    } else {
        $javaCmd = Get-Command java -ErrorAction SilentlyContinue
        if ($javaCmd) {
            $candidate = Join-Path (Split-Path (Split-Path $javaCmd.Source)) 'include'
            if (Test-Path (Join-Path $candidate 'jni.h')) { $JdkIncludeDir = $candidate }
        }
    }
}
if (-not $JdkIncludeDir -or -not (Test-Path (Join-Path $JdkIncludeDir 'jni.h'))) {
    throw 'Could not locate JDK include/jni.h. Set JAVA_HOME or pass -JdkIncludeDir.'
}

$cppDir = Join-Path $PSScriptRoot 'src\main\cpp'
$mdDir = Join-Path $cppDir 'android_jni_md'
$srcFile = Join-Path $cppDir 'aaudio_output.c'
$jniLibs = Join-Path $PSScriptRoot 'src\main\jniLibs'
$tempDir = Join-Path ([IO.Path]::GetTempPath()) ('pf_aaudio_stubs_' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $tempDir | Out-Null

$libcStubSrc = Join-Path $tempDir 'libc_stub.c'
$libdlStubSrc = Join-Path $tempDir 'libdl_stub.c'
Set-Content -Path $libcStubSrc -Value @'
void *malloc(unsigned long s) { (void)s; return 0; }
void *calloc(unsigned long n, unsigned long s) { (void)n; (void)s; return 0; }
void free(void *p) { (void)p; }
void *memset(void *d, int c, unsigned long n) { (void)c; (void)n; return d; }
void *memcpy(void *d, const void *s, unsigned long n) { (void)s; (void)n; return d; }
int sched_yield(void) { return 0; }
int clock_gettime(int id, void *tp) { (void)id; (void)tp; return 0; }
'@
Set-Content -Path $libdlStubSrc -Value @'
void *dlopen(const char *f, int fl) { (void)f; (void)fl; return 0; }
void *dlsym(void *h, const char *s) { (void)h; (void)s; return 0; }
'@

$targets = @(
    @{ Abi = 'arm64-v8a'; Target = 'aarch64-linux-android' },
    @{ Abi = 'x86_64';    Target = 'x86_64-linux-android'  }
)

try {
    foreach ($t in $targets) {
        $abiStubDir = Join-Path $tempDir $t.Abi
        New-Item -ItemType Directory -Force -Path $abiStubDir | Out-Null
        $libcSo = Join-Path $abiStubDir 'libc.so'
        $libdlSo = Join-Path $abiStubDir 'libdl.so'

        & $Zig cc -target $t.Target -shared -fPIC -nostdlib '-Wl,-soname,libc.so' -o $libcSo $libcStubSrc
        if ($LASTEXITCODE) { throw "Failed to build libc stub for $($t.Abi)" }
        & $Zig cc -target $t.Target -shared -fPIC -nostdlib '-Wl,-soname,libdl.so' -o $libdlSo $libdlStubSrc
        if ($LASTEXITCODE) { throw "Failed to build libdl stub for $($t.Abi)" }

        $outDir = Join-Path $jniLibs $t.Abi
        New-Item -ItemType Directory -Force -Path $outDir | Out-Null
        $outSo = Join-Path $outDir 'libpocketfit_aaudio.so'

        $extraFlags = @()
        if ($t.Abi -eq 'arm64-v8a') { $extraFlags += '-mno-outline-atomics' }

        & $Zig cc -target $t.Target -shared -fPIC -O2 -std=c11 -nostdlib `
            -fno-stack-protector -fno-exceptions @extraFlags `
            '-Wl,-z,max-page-size=16384' '-Wl,-soname,libpocketfit_aaudio.so' `
            -I $mdDir -I $JdkIncludeDir `
            $srcFile $libcSo $libdlSo -o $outSo
        if ($LASTEXITCODE) { throw "Failed to build libpocketfit_aaudio.so for $($t.Abi)" }
        Write-Host "Built $outSo ($([int]((Get-Item $outSo).Length / 1024)) KB)"
    }
}
finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tempDir
}
