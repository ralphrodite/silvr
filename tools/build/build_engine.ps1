<#
Builds the negs engine (spektrafilm-native) for arm64 Android and copies it into the app
as jniLibs/arm64-v8a/libnegs.so, where Android extracts it and allows it to run.

Needs: Rust with the aarch64-linux-android target (rustup), and the Android NDK under the
SDK in local.properties (or ANDROID_NDK_HOME). Uses the NDK's clang directly rather than
its .cmd wrappers. Jobs default to 4 to keep memory in check on an 8 GB machine.

Usage: powershell -File tools/build/build_engine.ps1 [-Profile android|android-dev|release]
#>
param([string]$Profile = "android")
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$api = 29

function Find-Ndk {
    if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) { return $env:ANDROID_NDK_HOME }
    if ($env:ANDROID_NDK_ROOT -and (Test-Path $env:ANDROID_NDK_ROOT)) { return $env:ANDROID_NDK_ROOT }
    $sdk = $env:ANDROID_HOME
    if (-not $sdk -or -not (Test-Path $sdk)) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk -or -not (Test-Path $sdk)) {
        $props = Join-Path $root "local.properties"
        if (Test-Path $props) {
            $line = Get-Content $props | Where-Object { $_ -like "sdk.dir=*" } | Select-Object -First 1
            if ($line) { $sdk = $line.Substring(8).Replace("\:", ":").Replace("\\", "\") }
        }
    }
    if (-not $sdk -or -not (Test-Path (Join-Path $sdk "ndk"))) {
        throw "No NDK found. Set ANDROID_NDK_HOME or install an NDK under your Android SDK."
    }
    $ndk = Get-ChildItem (Join-Path $sdk "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $ndk) { throw "No NDK under $sdk\ndk. Install one with the SDK Manager." }
    return $ndk.FullName
}

$ndk = Find-Ndk
$bin = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin"
$clang = Join-Path $bin "clang.exe"
if (-not (Test-Path $clang)) { throw "NDK clang not found at $clang" }

$target = "aarch64-linux-android"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $clang
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = "-C link-arg=--target=$target$api -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
$env:CC_aarch64_linux_android = Join-Path $bin "$target$api-clang.cmd"
$env:CXX_aarch64_linux_android = Join-Path $bin "$target$api-clang++.cmd"
$env:AR_aarch64_linux_android = Join-Path $bin "llvm-ar.exe"
if (-not $env:CARGO_BUILD_JOBS) { $env:CARGO_BUILD_JOBS = "4" }

$cargo = Join-Path $env:USERPROFILE ".cargo\bin\cargo.exe"
if (-not (Test-Path $cargo)) { $cargo = "cargo" }

$manifest = Join-Path $root "third_party\negs\Cargo.toml"
& $cargo build --manifest-path $manifest -p spektrafilm-native --target $target --profile $Profile
if ($LASTEXITCODE -ne 0) { throw "cargo build failed ($LASTEXITCODE)" }

$dir = if ($Profile -eq "dev") { "debug" } else { $Profile }
$built = Join-Path $root "third_party\negs\target\$target\$dir\spektrafilm-native"
$out = Join-Path $root "app\src\main\jniLibs\arm64-v8a"
New-Item -ItemType Directory -Force $out | Out-Null
Copy-Item $built (Join-Path $out "libnegs.so") -Force
$size = [math]::Round((Get-Item (Join-Path $out "libnegs.so")).Length / 1MB, 1)
Write-Host "engine -> app/src/main/jniLibs/arm64-v8a/libnegs.so ($size MB)"
