# Builds the AudioDrop Windows agent (desktop/app) with MSVC + Ninja.
#
# Prerequisites (see docs/build.md):
#   * Visual Studio 2022 (Community or Build Tools) with the C++ workload —
#     provides cmake.exe, ninja.exe and vcvars64.bat. Located via vswhere, or
#     pass -VSRoot "C:\Program Files\Microsoft Visual Studio\2022\Community".
#   * vcpkg — set VCPKG_ROOT to your checkout (the manifest in desktop/ does
#     the rest).
#
# Two quirks this script handles for you:
#   * if the project path contains non-ASCII characters, link.exe misreads its
#     response files as ANSI and every link fails on a mojibake path — the tree
#     is mapped to a drive letter (subst Z:) so the compiler sees ASCII paths;
#   * on some networks vcpkg's Schannel downloads fail on CRL checks — the
#     script routes vcpkg downloads through curl with --ssl-no-revoke. Harmless
#     on networks where the default would have worked too.

param(
    [string]$VSRoot = $env:AUDIODROP_VS_ROOT
)

$ErrorActionPreference = 'Stop'

$drive = 'Z:'

# --- find Visual Studio (cmake, ninja, vcvars64) -----------------------------
if (-not $VSRoot) {
    $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
    if (-not (Test-Path $vswhere)) { throw "vswhere not found - install Visual Studio 2022 with the C++ workload" }
    $VSRoot = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $VSRoot) { throw "no Visual Studio with the C++ workload found" }
}
$kernel = Join-Path $VSRoot 'Common7\IDE\CommonExtensions\Microsoft\CMake'
$cmake  = Join-Path $kernel 'CMake\bin\cmake.exe'
$ninja  = Join-Path $kernel 'Ninja\ninja.exe'
$vcvars = Join-Path $VSRoot 'VC\Auxiliary\Build\vcvars64.bat'

# --- the ASCII view ----------------------------------------------------------
$mapTarget = (& subst.exe) | Where-Object { $_ -like "$drive\:*" } | ForEach-Object {
    ($_ -split '=>\s*', 2)[1].Trim()
}

if ($PSScriptRoot -like "$drive\*") {
    if (-not $mapTarget) { throw "$drive is not a subst drive" }
    $root = $mapTarget                                   # launched through the drive
} else {
    $root = Split-Path -Parent $PSScriptRoot             # launched from the real path
    if ($mapTarget) {
        if ($mapTarget.TrimEnd('\') -ne $root.TrimEnd('\')) {
            throw "$drive already maps to $mapTarget"
        }
    } else {
        & subst.exe $drive $root
        if ($LASTEXITCODE -ne 0) { throw "subst $drive failed" }
    }
}
$z = "$drive\"

# --- locate vcpkg ------------------------------------------------------------
$vcpkgRoot = $env:VCPKG_ROOT
if (-not $vcpkgRoot) {
    $local = "$z.toolchain\vcpkg"
    if (Test-Path "$local\vcpkg.exe") { $vcpkgRoot = $local }
}
if (-not ($vcpkgRoot -and (Test-Path (Join-Path $vcpkgRoot 'vcpkg.exe')))) {
    throw "vcpkg not found - install it (https://learn.microsoft.com/vcpkg/get_started) and set VCPKG_ROOT"
}
$env:VCPKG_ROOT = $vcpkgRoot

foreach ($p in @($cmake, $ninja, $vcvars)) {
    if (-not (Test-Path $p)) { throw "missing: $p" }
}

# Optional download workaround (see header); only when the system curl exists.
$syscurl = Join-Path $env:SystemRoot 'System32\curl.exe'
if (Test-Path $syscurl) {
    $env:X_VCPKG_ASSET_SOURCES = "clear;x-script,$syscurl --ssl-no-revoke --retry 5 --retry-all-errors -L {url} --output {dst}"
}

$src  = "${z}desktop\app"
$out  = "${z}desktop\app\out\build\release"
$inst = "${z}desktop\vcpkg_installed"

$cfgArgs = @(
    '-S', $src,
    '-B', $out,
    '-G', 'Ninja',
    '-DCMAKE_BUILD_TYPE=Release',
    "-DCMAKE_MAKE_PROGRAM=$ninja",
    "-DCMAKE_TOOLCHAIN_FILE=$env:VCPKG_ROOT\scripts\buildsystems\vcpkg.cmake",
    '-DVCPKG_TARGET_TRIPLET=x64-windows-static-md',
    "-DVCPKG_INSTALLED_DIR=$inst",
    "-DVCPKG_MANIFEST_DIR=${z}desktop",
    '-DVCPKG_MANIFEST_MODE=ON'
)

$cmd = 'call "{0}" >nul && "{1}" {2} && "{1}" --build "{3}"' -f
    $vcvars, $cmake, ($cfgArgs -join ' '), $out

cmd.exe /c $cmd
if ($LASTEXITCODE -ne 0) { throw "build failed ($LASTEXITCODE)" }

$exe = Join-Path $root 'desktop\app\out\build\release\audiodrop.exe'
if (-not (Test-Path $exe)) { throw "no output: $exe" }
Write-Host "built: $exe"
