# Build, sign and verify the 脱岗TV APK on Windows.
#   powershell -ExecutionPolicy Bypass -File .\build.ps1
# Override the greeting with:  $env:GRLC_GREETING = "..."
param(
    [string]$Greeting = "",
    [string]$Sdk = "",
    [string]$Keystore = ""
)

$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot

# Optional: set GRLC_EXPECTED_CERT to a certificate SHA-256 to refuse any other signing key.
$ExpectedCertSha256 = if ($env:GRLC_EXPECTED_CERT) { $env:GRLC_EXPECTED_CERT.ToUpperInvariant() } else { "" }
$KsPass = if ($env:GRLC_KS_PASS) { $env:GRLC_KS_PASS } else { "android" }
$KeyPass = if ($env:GRLC_KEY_PASS) { $env:GRLC_KEY_PASS } else { $KsPass }
$KeyAlias = if ($env:GRLC_KEY_ALIAS) { $env:GRLC_KEY_ALIAS } else { "grlc-local" }
$OutputApk = Join-Path $PWD "dist\grlc-tv.apk"
$KeyStorePath = if ($Keystore) { [System.IO.Path]::GetFullPath($Keystore) } else { Join-Path $PWD ".signing\local.keystore" }
if (Test-Path -LiteralPath $OutputApk) { Remove-Item -LiteralPath $OutputApk -Force }
if (-not (Test-Path -LiteralPath $KeyStorePath)) {
    throw "Signing keystore not found: $KeyStorePath. Build refused to protect upgrade compatibility."
}

if (-not $Sdk) { $Sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "D:\Android\Sdk" } }
$BuildTools = Join-Path $Sdk "build-tools\34.0.0"
$AndroidJar = Join-Path $Sdk "platforms\android-34\android.jar"
$Aapt2 = Join-Path $BuildTools "aapt2.exe"
$D8 = Join-Path $BuildTools "d8.bat"
$ZipAlign = Join-Path $BuildTools "zipalign.exe"
$ApkSigner = Join-Path $BuildTools "apksigner.bat"

foreach ($tool in @($Aapt2, $D8, $ZipAlign, $ApkSigner, $AndroidJar)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing build dependency: $tool" }
}
if (-not $env:JAVA_HOME) { throw "JAVA_HOME is not set. Point it at a JDK 17." }
$Javac = Join-Path $env:JAVA_HOME "bin\javac.exe"
$KeyTool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
foreach ($tool in @($Javac, $KeyTool)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing JDK tool: $tool" }
}

# The greeting shown on Home when no name is saved in Settings.
if (-not $Greeting) { $Greeting = $env:GRLC_GREETING }
if (-not $Greeting -and (Test-Path -LiteralPath ".local\greeting.txt")) {
    $line = Get-Content -LiteralPath ".local\greeting.txt" -Encoding UTF8 -TotalCount 1
    if ($line) { $Greeting = $line.Trim() }
}
if (-not $Greeting) { $Greeting = ([char]0x4F60).ToString() + ([char]0x597D).ToString() }

# Classes and dex are wiped on every build: a stale class left behind after a package rename would be
# bundled into the dex under its old name (and javac would not overwrite it).
foreach ($dir in @("build\classes", "build\dex")) {
    if (Test-Path -LiteralPath $dir) { Remove-Item -LiteralPath $dir -Recurse -Force }
}
foreach ($dir in @("build\classes", "build\dex", "dist")) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
foreach ($path in @("build\resources.zip", "build\resources.apk", "build\unsigned.apk", "build\aligned.apk", "build\overlay.zip")) {
    if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Force }
}
if (Test-Path -LiteralPath "build\overlay") { Remove-Item -LiteralPath "build\overlay" -Recurse -Force }
if (Test-Path -LiteralPath "build\generated") { Remove-Item -LiteralPath "build\generated" -Recurse -Force }

# Escaping follows aapt2's string syntax: backslash and quotes first, then @ and ?.
$escaped = $Greeting.Replace("\", "\\").Replace("'", "\'").Replace('"', '\"').Replace("@", "\@").Replace("?", "\?")
$greetingXml = '<resources><string name="greeting">' + [System.Security.SecurityElement]::Escape($escaped) + '</string></resources>'
New-Item -ItemType Directory -Force -Path "build\overlay\values" | Out-Null
[System.IO.File]::WriteAllText((Join-Path $PWD "build\overlay\values\greeting.xml"), $greetingXml, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "Compiling resources..."
& $Aapt2 compile --dir res -o build\resources.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& $Aapt2 compile --dir build\overlay -o build\overlay.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile (overlay) failed" }

Write-Host "Linking resources..."
& $Aapt2 link -o build\resources.apk -I $AndroidJar --manifest AndroidManifest.xml --java build\generated --auto-add-overlay build\resources.zip -R build\overlay.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "Compiling Java..."
$sources = Get-ChildItem -Path src, build\generated -Recurse -Filter *.java | ForEach-Object { $_.FullName }
if (-not $sources) { throw "No Java sources found" }
[System.IO.File]::WriteAllLines((Join-Path $PWD "build\sources.txt"), $sources, (New-Object System.Text.UTF8Encoding($false)))
& $Javac -encoding UTF-8 --release 8 -classpath $AndroidJar -d build\classes "@build\sources.txt"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "Dexing..."
$classes = Get-ChildItem -Path build\classes -Recurse -Filter *.class | ForEach-Object { $_.FullName }
[System.IO.File]::WriteAllLines((Join-Path $PWD "build\classes.txt"), $classes, (New-Object System.Text.UTF8Encoding($false)))
& $D8 --lib $AndroidJar --min-api 24 --output build\dex "@build\classes.txt"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "Packaging..."
Copy-Item -LiteralPath "build\resources.apk" -Destination "build\unsigned.apk" -Force
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open((Join-Path $PWD "build\unsigned.apk"), [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
    $dex = [System.IO.File]::ReadAllBytes((Join-Path $PWD "build\dex\classes.dex"))
    $stream = $entry.Open()
    try { $stream.Write($dex, 0, $dex.Length) } finally { $stream.Dispose() }
} finally { $zip.Dispose() }

& $ZipAlign -f -p 4 build\unsigned.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "Signing..."
& $ApkSigner sign --ks $KeyStorePath --ks-pass "pass:$KsPass" --key-pass "pass:$KeyPass" --ks-key-alias $KeyAlias --out $OutputApk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }
$verifyOutput = & $ApkSigner verify --verbose --print-certs $OutputApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
$certMatch = [regex]::Match(($verifyOutput -join "`n"), "Signer #1 certificate SHA-256 digest:\s*([0-9A-Fa-f]{64})")
if (-not $certMatch.Success) { throw "Unable to read signing certificate fingerprint." }
$actualCertSha256 = $certMatch.Groups[1].Value.ToUpperInvariant()
Write-Host "Signing certificate SHA-256: $actualCertSha256"
if ($ExpectedCertSha256 -and $actualCertSha256 -ne $ExpectedCertSha256) {
    Remove-Item -LiteralPath $OutputApk -Force
    throw "Unexpected signing certificate: $actualCertSha256"
}

$apk = Get-Item -LiteralPath $OutputApk
Write-Host ("Built {0} ({1:N1} MB)" -f ($apk.FullName), ($apk.Length / 1MB))
exit 0
