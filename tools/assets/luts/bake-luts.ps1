# Bakes negs / spektrafilm film + print stocks into sRGB -> sRGB 3D LUTs for the camera app,
# then packs each .cube into a tiled PNG under app\src\main\assets\luts with a manifest.json
# that carries each stock's curated target_print, halation, and rms_granularity-scaled grain.
#
# Uses local third_party\negs\target\release\spektrafilm-native.exe when present (faster and
# stays bit-identical to the bundled native engine), or falls back to uvx spektrafilm.
#   powershell -ExecutionPolicy Bypass -File tools\assets\luts\bake-luts.ps1
param(
  [int]$Resolution = 33,
  [string]$Spektrafilm = 'git+https://github.com/andreavolpato/spektrafilm.git'
)
$ErrorActionPreference = 'Stop'

# spektrafilm writes long bundle names, so bake into a short path (Windows MAX_PATH).
$work = Join-Path $env:TEMP 'sfl'
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory -Force $work | Out-Null

# film profile, curated target_print profile. Reversal stocks scan transparency directly.
$stocks = @(
  @('kodak_portra_160',       'kodak_portra_endura'),
  @('kodak_portra_400',       'kodak_portra_endura'),
  @('kodak_portra_800',       'kodak_portra_endura'),
  @('kodak_portra_800_push1', 'kodak_portra_endura'),
  @('kodak_portra_800_push2', 'kodak_portra_endura'),
  @('kodak_ektar_100',        'kodak_portra_endura'),
  @('kodak_gold_200',         'kodak_portra_endura'),
  @('kodak_ultramax_400',     'kodak_portra_endura'),
  @('kodak_verita_200d',      'kodak_2383'),
  @('fujifilm_c200',          'fujifilm_crystal_archive_typeii'),
  @('fujifilm_pro_400h',      'fujifilm_crystal_archive_typeii'),
  @('fujifilm_xtra_400',      'fujifilm_crystal_archive_typeii'),
  @('kodak_vision3_50d',      'kodak_2383'),
  @('kodak_vision3_250d',     'kodak_2383'),
  @('kodak_vision3_200t',     'kodak_2383'),
  @('kodak_vision3_500t',     'kodak_2383')
)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$assets = Join-Path $repoRoot 'app\src\main\assets'
$luts = Join-Path $assets 'luts'
$nativeExe = Join-Path $repoRoot 'third_party\negs\target\release\spektrafilm-native.exe'
$dataDir = Join-Path $repoRoot 'third_party\negs\data'

if (Test-Path $nativeExe) {
  Write-Host "Baking LUTs via local $nativeExe ($Resolution^3)"
  uv run --no-project (Join-Path $PSScriptRoot 'dump_effects.py') --bake $nativeExe $dataDir $luts $Resolution
  if ($LASTEXITCODE -ne 0) { throw 'local negs LUT bake failed' }
  return
}

foreach ($s in $stocks) {
  Write-Host "baking $($s[0]) on $($s[1])"
  # One folder per stock: bundle names drop the push suffix, so Portra 800 pushes would collide.
  uvx --python 3.13 --from $Spektrafilm spektrafilm-lut build `
    --film $s[0] --print $s[1] --input srgb --output srgb `
    --topology 1lut --resolution $Resolution --out (Join-Path $work $s[0])
  if ($LASTEXITCODE -ne 0) { throw "bake failed for $($s[0])" }
}

uv run --python 3.13 --no-project --with $Spektrafilm (Join-Path $PSScriptRoot 'bake_slides.py') $work $Resolution
if ($LASTEXITCODE -ne 0) { throw 'slide bake failed' }

uv run --python 3.13 --no-project (Join-Path $PSScriptRoot 'cube_to_png.py') $work $luts
if ($LASTEXITCODE -ne 0) { throw 'packing failed' }
uv run --python 3.13 --no-project --with $Spektrafilm (Join-Path $PSScriptRoot 'dump_effects.py') $luts
if ($LASTEXITCODE -ne 0) { throw 'effect parameter dump failed' }
Copy-Item (Get-ChildItem $work -Recurse -Filter 'SPEKTRAFILM_LICENSE.txt' | Select-Object -First 1).FullName `
  (Join-Path $assets 'SPEKTRAFILM_LICENSE.txt')
