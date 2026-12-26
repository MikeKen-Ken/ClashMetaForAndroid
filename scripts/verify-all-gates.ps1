param(
    [switch]$SkipGradle,
    [switch]$SkipAndroidNdk,
    [switch]$RunBenchmarks
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent

function Resolve-Java17OrNewer {
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME 'bin/java.exe'
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    $progFiles = @($env:ProgramFiles, ${env:ProgramFiles(x86)}) | Where-Object { $_ }
    $searchDirs = @()
    foreach ($pf in $progFiles) {
        $searchDirs += (Join-Path $pf 'Eclipse Adoptium')
        $searchDirs += (Join-Path $pf 'Java')
        $searchDirs += (Join-Path $pf 'Microsoft')
    }
    foreach ($dir in $searchDirs) {
        if (!(Test-Path -LiteralPath $dir)) { continue }
        $found = Get-ChildItem -LiteralPath $dir -Recurse -Filter 'java.exe' -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -notmatch 'jre1\.8' } |
            Sort-Object FullName -Descending |
            Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    return 'java'
}

$javaExe = Resolve-Java17OrNewer
$javaHomeDir = Split-Path (Split-Path $javaExe -Parent) -Parent
$sdkDir = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android/Sdk' }

Write-Host '[1/7] Running static DNS leak audit & JS clash script regression tests...' -ForegroundColor Cyan
& node (Join-Path $PSScriptRoot 'audit-dns-config.mjs')
if ($LASTEXITCODE -ne 0) { throw 'Static DNS audit failed.' }
& node --test (Join-Path $PSScriptRoot 'test-dns-audit.mjs') (Join-Path $PSScriptRoot 'test-clash-script.mjs')
if ($LASTEXITCODE -ne 0) { throw 'DNS audit / Clash script Node tests failed.' }

Write-Host '[2/7] Running Mihomo core regression tests...' -ForegroundColor Cyan
Push-Location (Join-Path $root 'core/src/foss/golang/clash')
try {
    & go test -count=1 ./networkrecovery ./adapter ./adapter/outboundgroup ./adapter/provider ./dns ./hub/route ./hub/executor ./component/pool ./listener/sing_tun ./tunnel/statistic ./component/sniffer
    if ($LASTEXITCODE -ne 0) { throw 'Mihomo core tests failed.' }
} finally {
    Pop-Location
}

Write-Host '[3/7] Running parent Go native regression tests & benchmarks...' -ForegroundColor Cyan
Push-Location (Join-Path $root 'core/src/foss/golang')
try {
    & go test -count=1 cfa/native/platform cfa/native/connectivity cfa/native/tunnel cfa/native/diaglog cfa/native/config cfa/native/app
    if ($LASTEXITCODE -ne 0) { throw 'Parent Go native tests failed.' }
    if ($RunBenchmarks) {
        & go test '-run=^$' '-bench=.' -benchmem '-benchtime=500ms' cfa/native/connectivity cfa/native/diaglog cfa/native/tunnel
        if ($LASTEXITCODE -ne 0) { throw 'Parent Go native benchmarks failed.' }
    }
} finally {
    Pop-Location
}

if (-not $SkipAndroidNdk) {
    $ndkBin = Join-Path $sdkDir 'ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin'
    $ndkSysroot = Join-Path $sdkDir 'ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/sysroot'
    if (Test-Path -LiteralPath (Join-Path $ndkBin 'clang.exe')) {
        Write-Host '[4/7] Verifying Android arm64-v8a CGO libclash.so + JNI C libbridge.so compile & link...' -ForegroundColor Cyan
        $ndkOut = Join-Path $env:TEMP ('opencode-ndk-gate-' + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Force -Path $ndkOut | Out-Null
        try {
            $env:CGO_ENABLED = '1'
            $env:GOOS = 'android'
            $env:GOARCH = 'arm64'
            $env:CC = Join-Path $ndkBin 'aarch64-linux-android21-clang.cmd'
            $env:CXX = Join-Path $ndkBin 'aarch64-linux-android21-clang++.cmd'
            Push-Location (Join-Path $root 'core/src/foss/golang')
            try {
                & go build -tags 'foss,with_gvisor,cmfa' -buildmode=c-shared -o (Join-Path $ndkOut 'libclash.so') cfa/native
                if ($LASTEXITCODE -ne 0) { throw 'Go android/arm64 c-shared build failed.' }
            } finally {
                Pop-Location
            }
            $verIn = Get-Content -LiteralPath (Join-Path $root 'core/src/main/cpp/version.h.in') -Raw
            ($verIn -replace '@GIT_VERSION@', 'gate') | Set-Content -LiteralPath (Join-Path $ndkOut 'version.h') -Encoding utf8
            & (Join-Path $ndkBin 'clang.exe') --target=aarch64-linux-android21 "--sysroot=$ndkSysroot" -shared -fPIC -Wall -Wextra -Wno-unused-parameter `
                "-I$ndkOut" "-I$(Join-Path $root 'core/src/main/cpp')" "-I$(Join-Path $root 'core/src/main/golang/native')" `
                (Join-Path $root 'core/src/main/cpp/main.c') `
                (Join-Path $root 'core/src/main/cpp/network_diagnostics.c') `
                (Join-Path $root 'core/src/main/cpp/jni_helper.c') `
                (Join-Path $root 'core/src/main/cpp/bridge_helper.c') `
                "-L$ndkOut" -lclash -llog '-Wl,-z,max-page-size=16384' -o (Join-Path $ndkOut 'libbridge.so')
            if ($LASTEXITCODE -ne 0) { throw 'JNI C libbridge.so compile & link failed.' }
        } finally {
            Remove-Item Env:CGO_ENABLED, Env:GOOS, Env:GOARCH, Env:CC, Env:CXX -ErrorAction SilentlyContinue
            Remove-Item -LiteralPath $ndkOut -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}

Write-Host '[5/7] Running isolated JVM/Rust scripts & connection row benchmark...' -ForegroundColor Cyan
& pwsh -NoProfile -File (Join-Path $PSScriptRoot 'test-connection-rows.ps1') -Java $javaExe -Benchmark:$RunBenchmarks
if ($LASTEXITCODE -ne 0) { throw 'test-connection-rows.ps1 failed.' }
& pwsh -NoProfile -File (Join-Path $PSScriptRoot 'test-network-health.ps1') -Java $javaExe -DownloadDependencies
if ($LASTEXITCODE -ne 0) { throw 'test-network-health.ps1 failed.' }
& pwsh -NoProfile -File (Join-Path $PSScriptRoot 'test-desktop-network-policy.ps1')
if ($LASTEXITCODE -ne 0) { throw 'test-desktop-network-policy.ps1 failed.' }

Write-Host '[6/7] Running desktop submodule (clash-verge-rev) TS/Node/Vendored-Parity/Rust gates...' -ForegroundColor Cyan
Push-Location (Join-Path $root 'clash-verge-rev')
try {
    & corepack pnpm exec tsc --noEmit
    if ($LASTEXITCODE -ne 0) { throw 'Desktop tsc --noEmit failed.' }
    & node -e 'const fs=require("fs"),assert=require("assert");const root="vendor/tauri-plugin-mihomo";for(const f of ["guest-js/index.ts","dist-js/index.js","dist-js/index.cjs"]){const s=fs.readFileSync(root+"/"+f,"utf8");assert(s.includes("cleanupCallback"),f+" missing cleanupCallback");assert(s.includes("this.channel"),f+" missing channel field");}const dts=fs.readFileSync(root+"/dist-js/index.d.ts","utf8");assert(dts.includes("channel?: Channel<Message>"),"index.d.ts missing channel constructor param");'
    if ($LASTEXITCODE -ne 0) { throw 'Vendored tauri-plugin-mihomo multi-entry parity check failed.' }
    $testFiles = Get-ChildItem -LiteralPath 'scripts' -File |
        Where-Object { $_.Name -match '\.test\.(cjs|mjs)$' -and $_.Name -ne 'connection-storage.test.cjs' } |
        Sort-Object Name |
        ForEach-Object { "scripts/$($_.Name)" }
    & node --test @testFiles
    if ($LASTEXITCODE -ne 0) { throw 'Desktop Node regression suite failed.' }
    $pluginTarget = Join-Path $env:TEMP 'opencode-mihomo-plugin-target'
    $env:CARGO_TARGET_DIR = $pluginTarget
    try {
        & cargo test --manifest-path vendor/tauri-plugin-mihomo/Cargo.toml --lib
        if ($LASTEXITCODE -ne 0) { throw 'tauri-plugin-mihomo Rust unit tests failed.' }
    } finally {
        Remove-Item Env:CARGO_TARGET_DIR -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath $pluginTarget, 'vendor/tauri-plugin-mihomo/bindings' -Recurse -Force -ErrorAction SilentlyContinue
    }
} finally {
    Pop-Location
}

if (-not $SkipGradle) {
    Write-Host '[7/7] Running Android Gradle unit tests & Kotlin compilation...' -ForegroundColor Cyan
    $tempGradleHome = Join-Path $env:TEMP 'opencode-clash-gradle-home'
    New-Item -ItemType Directory -Force -Path $tempGradleHome | Out-Null
    $userGradle = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
    foreach ($sub in @('wrapper', 'caches\modules-2', 'caches\jars-9')) {
        $src = Join-Path $userGradle $sub
        $dst = Join-Path $tempGradleHome $sub
        if ((Test-Path -LiteralPath $src) -and !(Test-Path -LiteralPath $dst)) {
            New-Item -ItemType Directory -Force -Path (Split-Path $dst -Parent) | Out-Null
            cmd /c mklink /J "$dst" "$src" | Out-Null
        }
    }
    $verOut = (& $javaExe -version 2>&1 | Out-String)
    $initArgs = @()
    if ($verOut -match '"17\.') {
        $initScript = Join-Path $tempGradleHome 'jdk17-compat.init.gradle'
        @'
allprojects {
    afterEvaluate { proj ->
        def androidExt = proj.extensions.findByName("android")
        if (androidExt != null) {
            androidExt.compileOptions.sourceCompatibility = JavaVersion.VERSION_17
            androidExt.compileOptions.targetCompatibility = JavaVersion.VERSION_17
        }
        proj.tasks.matching { it.class.name.contains("KotlinCompile") }.configureEach {
            if (it.hasProperty("kotlinOptions")) {
                it.kotlinOptions.jvmTarget = "17"
            }
        }
    }
}
'@ | Set-Content -LiteralPath $initScript -Encoding utf8
        $initArgs = @('-I', $initScript)
    }
    Push-Location $root
    $prevJavaHome = $env:JAVA_HOME
    $prevAndroidHome = $env:ANDROID_HOME
    $prevGradleHome = $env:GRADLE_USER_HOME
    try {
        $env:JAVA_HOME = $javaHomeDir
        $env:ANDROID_HOME = $sdkDir
        $env:GRADLE_USER_HOME = $tempGradleHome
        & .\gradlew.bat --no-daemon @initArgs :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest :app:compileAlphaDebugKotlin
        if ($LASTEXITCODE -ne 0) { throw 'Android Gradle unit tests or Kotlin compilation failed.' }
    } finally {
        $env:JAVA_HOME = $prevJavaHome
        $env:ANDROID_HOME = $prevAndroidHome
        $env:GRADLE_USER_HOME = $prevGradleHome
        Pop-Location
    }
}

Write-Host 'ALL GATES PASSED SUCCESSFULLY.' -ForegroundColor Green
