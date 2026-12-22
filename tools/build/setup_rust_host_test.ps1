<#
.SYNOPSIS
    Sets up the local GNU `as.exe` shim so host `cargo test` works on Windows GNU Rust.
.DESCRIPTION
    Crates using `raw-dylib` (getrandom, windows-link) invoke `dlltool.exe`, which spawns `as`
    from its own directory. This script builds a tiny std-only `as.exe` shim forwarding to the
    Android NDK's `clang.exe --target=x86_64-w64-windows-gnu -c -x assembler` inside
    `third_party/negs/.host-test-bin/` (gitignored; never touches the rustup toolchain), and
    copies `dlltool.exe` + `libwinpthread-1.dll` beside it.

.EXAMPLE
    .\tools\build\setup_rust_host_test.ps1
    .\tools\build\setup_rust_host_test.ps1 -RunTests
#>
[CmdletBinding()]
param(
    [switch]$RunTests
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$negsDir = Join-Path $root "third_party\negs"
$binDir = Join-Path $negsDir ".host-test-bin"

function Find-NdkClang {
    $ndk = $env:ANDROID_NDK_HOME
    if (-not $ndk -or -not (Test-Path $ndk)) {
        $props = Join-Path $root "local.properties"
        $line = Get-Content $props | Where-Object { $_ -like "sdk.dir=*" } | Select-Object -First 1
        $sdk = $line.Substring(8).Replace("\:", ":").Replace("\\", "\")
        $ndk = (Get-ChildItem (Join-Path $sdk "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
    }
    $clang = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"
    if (-not (Test-Path $clang)) { throw "NDK clang.exe not found at $clang" }
    return $clang
}

$rustc = Join-Path $env:USERPROFILE ".cargo\bin\rustc.exe"
$cargo = Join-Path $env:USERPROFILE ".cargo\bin\cargo.exe"
if (-not (Test-Path $rustc)) { throw "rustc.exe not found at $rustc" }

$clang = Find-NdkClang
$sysroot = (& $rustc --print sysroot).Trim()
$selfContained = Join-Path $sysroot "lib\rustlib\x86_64-pc-windows-gnu\bin\self-contained"
$dlltool = Join-Path $selfContained "dlltool.exe"
if (-not (Test-Path $dlltool)) { throw "dlltool.exe not found at $dlltool" }

New-Item -ItemType Directory -Force -Path $binDir | Out-Null
Copy-Item $dlltool (Join-Path $binDir "dlltool.exe") -Force
$pthread = Join-Path $selfContained "libwinpthread-1.dll"
if (Test-Path $pthread) { Copy-Item $pthread (Join-Path $binDir "libwinpthread-1.dll") -Force }

$shimSrc = Join-Path $binDir "as_shim.rs"
@'
use std::env;
use std::process::{Command, exit};

fn main() {
    let clang = env::var("AS_SHIM_CLANG").expect("AS_SHIM_CLANG must point to NDK clang.exe");
    let args: Vec<String> = env::args().skip(1).filter(|a| a != "--64").collect();
    let status = Command::new(&clang)
        .arg("--target=x86_64-w64-windows-gnu")
        .arg("-c")
        .arg("-x")
        .arg("assembler")
        .args(&args)
        .status()
        .unwrap_or_else(|e| panic!("failed to launch {clang}: {e}"));
    exit(status.code().unwrap_or(1));
}
'@ | Set-Content -Path $shimSrc -Encoding ASCII

$shimExe = Join-Path $binDir "as.exe"
& $rustc --edition 2021 -O $shimSrc -o $shimExe
if ($LASTEXITCODE -ne 0) { throw "Failed to compile as.exe shim ($LASTEXITCODE)" }
Remove-Item $shimSrc -ErrorAction SilentlyContinue

Write-Host "Host test shim ready in: $binDir" -ForegroundColor Green
Write-Host "  AS_SHIM_CLANG=$clang"

if ($RunTests) {
    $env:AS_SHIM_CLANG = $clang
    $env:PATH = "$binDir;$env:USERPROFILE\.cargo\bin;$env:PATH"
    & $cargo test --manifest-path (Join-Path $negsDir "Cargo.toml") -p spektrafilm-io -p spektrafilm-native
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} else {
    Write-Host "`nRun host Rust tests with:"
    Write-Host "  `$env:AS_SHIM_CLANG = `"$clang`""
    Write-Host "  `$env:PATH = `"$binDir;$env:USERPROFILE\.cargo\bin;`$env:PATH`""
    Write-Host "  cargo test --manifest-path third_party\negs\Cargo.toml -p spektrafilm-io -p spektrafilm-native"
}
