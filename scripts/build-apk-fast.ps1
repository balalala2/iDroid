# SPDX-License-Identifier: GPL-3.0-or-later
# Fast local Windows APK builder for iDroid Xiaomi 18 Pro Max fork (~5 seconds).
# Recompiles Java/res cleanly via aapt2 + javac + d8 and reuses prebuilt native libs/assets
# from a base CI-built APK (default: out/iDroid-0bce211/iDroid-0bce211.apk).
param(
    [string]$BaseApk = "out\iDroid-0bce211\iDroid-0bce211.apk",
    [string]$GpuSourceApk = "",
    [string]$OutApk = "out\iDroid-xiaomi18pm-local.apk",
    [string]$VersionName = "0.8-x18pm",
    [int]$VersionCode = 80103,
    [string]$SdkRoot = "C:\Android\Sdk",
    [string]$JavaHome = "C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot",
    [switch]$Install
)

$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Set-Location $RepoRoot

$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$env:PATH"

$btDir = Get-ChildItem "$SdkRoot\build-tools" | Sort-Object Name | Select-Object -Last 1
if (-not $btDir) { throw "No build-tools found under $SdkRoot\build-tools" }
$BT = $btDir.FullName
$JAR = "$SdkRoot\platforms\android-36\android.jar"
if (-not (Test-Path $JAR)) {
    $JAR = (Get-ChildItem "$SdkRoot\platforms\android-*\android.jar" | Sort-Object FullName | Select-Object -Last 1).FullName
}
if (-not (Test-Path $BaseApk)) { throw "Base APK not found: $BaseApk" }

$O = Join-Path $RepoRoot "build\apk-fast"
if (Test-Path $O) { Remove-Item -Recurse -Force $O }
New-Item -ItemType Directory -Force "$O\classes","$O\dex","$O\gen" | Out-Null

Write-Host "[1/6] aapt2 compile & link (v$VersionName / $VersionCode)..."
& "$BT\aapt2.exe" compile --dir app\res -o "$O\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$BT\aapt2.exe" link --debug-mode -o "$O\base.apk" -I $JAR --manifest app\AndroidManifest.xml --java "$O\gen" `
    --version-code $VersionCode --version-name $VersionName "$O\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[2/6] javac (--release 8)..."
$javaFiles = @(Get-ChildItem -Recurse app\src, "$O\gen" -Filter "*.java" | ForEach-Object { $_.FullName })
$javaList = "$O\java-sources.txt"
$javaFiles | Set-Content -Encoding ASCII $javaList
& javac -encoding UTF-8 --release 8 -Xlint:-options -cp $JAR -d "$O\classes" "@$javaList"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/6] d8 -> classes.dex..."
$classFiles = @(Get-ChildItem -Recurse "$O\classes" -Filter "*.class" | ForEach-Object { $_.FullName })
$dexList = "$O\dex-args.txt"
$classFiles | Set-Content -Encoding ASCII $dexList
& "$BT\d8.bat" --lib $JAR --min-api 26 --output "$O\dex" "@$dexList"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# Compile native evdev-touch (EVIOCGRAB direct touch takeover) if NDK is installed
$evdevSo = "$O\libevdevtouch.so"
$ndkClang = "$SdkRoot\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android29-clang.cmd"
if ((Test-Path "tools\evdev-touch.c") -and (Test-Path $ndkClang)) {
    Write-Host "[3.5/6] clang -> libevdevtouch.so (EVIOCGRAB direct touch)..."
    & $ndkClang -O2 -Wall -Wextra -fPIE -pie -o $evdevSo "tools\evdev-touch.c"
    if ($LASTEXITCODE -ne 0) { throw "clang evdev-touch.c failed" }
}

Write-Host "[4/6] Merging classes.dex + prebuilt lib/ & assets/ from base APK..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$baseZip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $BaseApk).Path)
$outZip = [System.IO.Compression.ZipFile]::Open("$O\base.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    # Add new classes.dex
    $dexEntry = $outZip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
    $sIn = [System.IO.File]::OpenRead("$O\dex\classes.dex")
    $sOut = $dexEntry.Open()
    $sIn.CopyTo($sOut)
    $sOut.Close(); $sIn.Close()

    # Copy lib/ and assets/ from base APK (optionally overriding GPU libs/bundles from GpuSourceApk)
    $gpuOverrides = @("lib/arm64-v8a/libgpuhost.so","lib/arm64-v8a/libreims_vgpu.so","lib/arm64-v8a/libreims_vgpu_compile.so")
    $useGpuSrc = ($GpuSourceApk -ne "") -and (Test-Path $GpuSourceApk)
    foreach ($e in $baseZip.Entries) {
        if ($e.FullName.StartsWith("lib/") -or $e.FullName.StartsWith("assets/")) {
            if ($e.FullName.EndsWith("/")) { continue }
            if ($useGpuSrc -and (($gpuOverrides -contains $e.FullName) -or $e.FullName.StartsWith("assets/gpu/"))) { continue }
            $existing = $outZip.GetEntry($e.FullName)
            if ($existing) { $existing.Delete() }
            $level = if ($e.FullName.EndsWith(".so")) { [System.IO.Compression.CompressionLevel]::NoCompression } else { [System.IO.Compression.CompressionLevel]::Optimal }
            $ne = $outZip.CreateEntry($e.FullName, $level)
            $inS = $e.Open(); $outS = $ne.Open()
            $inS.CopyTo($outS)
            $outS.Close(); $inS.Close()
        }
    }
    if ($useGpuSrc) {
        Write-Host "    Using stable GPU stack from $GpuSourceApk"
        $gpuZip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $GpuSourceApk).Path)
        try {
            foreach ($e in $gpuZip.Entries) {
                if (($gpuOverrides -contains $e.FullName) -or $e.FullName.StartsWith("assets/gpu/")) {
                    if ($e.FullName.EndsWith("/")) { continue }
                    $existing = $outZip.GetEntry($e.FullName)
                    if ($existing) { $existing.Delete() }
                    $level = if ($e.FullName.EndsWith(".so")) { [System.IO.Compression.CompressionLevel]::NoCompression } else { [System.IO.Compression.CompressionLevel]::Optimal }
                    $ne = $outZip.CreateEntry($e.FullName, $level)
                    $inS = $e.Open(); $outS = $ne.Open()
                    $inS.CopyTo($outS)
                    $outS.Close(); $inS.Close()
                }
            }
            # Add compiled libevdevtouch.so (uncompressed for direct exec from nativeLibraryDir)
    if (Test-Path $evdevSo) {
        $existing = $outZip.GetEntry("lib/arm64-v8a/libevdevtouch.so")
        if ($existing) { $existing.Delete() }
        $ne = $outZip.CreateEntry("lib/arm64-v8a/libevdevtouch.so", [System.IO.Compression.CompressionLevel]::NoCompression)
        $inS = [System.IO.File]::OpenRead($evdevSo); $outS = $ne.Open()
        $inS.CopyTo($outS)
        $outS.Close(); $inS.Close()
    }
} finally {
            $gpuZip.Dispose()
        }
    }
    # Add compiled libevdevtouch.so (uncompressed for direct exec from nativeLibraryDir)
    if (Test-Path $evdevSo) {
        $existing = $outZip.GetEntry("lib/arm64-v8a/libevdevtouch.so")
        if ($existing) { $existing.Delete() }
        $ne = $outZip.CreateEntry("lib/arm64-v8a/libevdevtouch.so", [System.IO.Compression.CompressionLevel]::NoCompression)
        $inS = [System.IO.File]::OpenRead($evdevSo); $outS = $ne.Open()
        $inS.CopyTo($outS)
        $outS.Close(); $inS.Close()
    }
} finally {
    $outZip.Dispose()
    $baseZip.Dispose()
}

Write-Host "[5/6] zipalign -p 4..."
New-Item -ItemType Directory -Force (Split-Path $OutApk) | Out-Null
& "$BT\zipalign.exe" -f -p 4 "$O\base.apk" "$O\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] apksigner (persistent local keystore)..."
$keystore = Join-Path $RepoRoot "build\xiaomi18pm.keystore"
if (-not (Test-Path $keystore)) {
    & keytool -genkeypair -v -keystore $keystore -storepass idroid18pm -keypass idroid18pm `
        -alias x18pm -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=iDroid-X18PM,O=Local" | Out-Null
}
& "$BT\apksigner.bat" sign --ks $keystore --ks-pass pass:idroid18pm --key-pass pass:idroid18pm `
    --out $OutApk "$O\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$sizeMB = [Math]::Round((Get-Item $OutApk).Length / 1MB, 2)
Write-Host "SUCCESS: $OutApk ($sizeMB MB)"

if ($Install) {
    $adb = "C:\platform-tools\adb.exe"
    Write-Host "Installing via adb (root pm install for HyperOS)..."
    & $adb push $OutApk /data/local/tmp/idroid-local.apk
    & $adb shell "su -c 'pm install -r /data/local/tmp/idroid-local.apk && rm -f /data/local/tmp/idroid-local.apk'"
}
