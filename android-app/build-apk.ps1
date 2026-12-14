# Builds a signed installable DeskRadar-Guard.apk using official Android SDK 34 tools (no Gradle daemon needed).
param(
    [string]$Jdk = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "E:\JDK\jdk-17.0.2" }),
    [string]$Platform = "$env:LOCALAPPDATA\AndroidSdk34\android-34-ext12",
    [string]$BuildTools = "$env:LOCALAPPDATA\AndroidSdk34\android-14"
)
$ErrorActionPreference = 'Stop'

function Invoke-Checked($exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "$exe exited with $LASTEXITCODE" }
}

$root = $PSScriptRoot
$src = "$root\app\src\main"
$build = "$root\app\build"
$work = "$build\sdk\work"
$out = "$build\outputs\apk\debug"
$keyDir = "$env:LOCALAPPDATA\DeskRadar-Guard"
$key = "$keyDir\debug.jks"
$androidJar = "$Platform\android.jar"

foreach ($file in @("$Jdk\bin\javac.exe", $androidJar, "$BuildTools\aapt2.exe", "$BuildTools\lib\d8.jar")) {
    if (!(Test-Path -LiteralPath $file)) { throw "Missing required SDK tool: $file" }
}

if (Test-Path -LiteralPath $work) {
    Remove-Item -LiteralPath $work -Recurse -Force
}
New-Item -ItemType Directory -Force "$work\classes","$work\dex",$out,$keyDir | Out-Null

$manifest = [IO.File]::ReadAllText("$src\AndroidManifest.xml").Replace('<manifest ', '<manifest package="io.deskradar.guard" ')
[IO.File]::WriteAllText("$work\AndroidManifest.xml", $manifest)

Invoke-Checked "$BuildTools\aapt2.exe" @(
    'link', '-I', $androidJar,
    '--manifest', "$work\AndroidManifest.xml",
    '--min-sdk-version', '26',
    '--target-sdk-version', '34',
    '--version-code', '4',
    '--version-name', '1.1.1',
    '-o', "$work\base.apk"
)

$sources = @(Get-ChildItem "$src\java" -Recurse -Filter '*.java' | ForEach-Object FullName)
Invoke-Checked "$Jdk\bin\javac.exe" (@(
    '-encoding', 'UTF-8',
    '-source', '8',
    '-target', '8',
    '-bootclasspath', "$androidJar;$BuildTools\core-lambda-stubs.jar",
    '-d', "$work\classes"
) + $sources)

Invoke-Checked "$Jdk\bin\jar.exe" @('cf', "$work\app.jar", '-C', "$work\classes", '.')
Invoke-Checked "$Jdk\bin\java.exe" @(
    '-cp', "$BuildTools\lib\d8.jar",
    'com.android.tools.r8.D8',
    '--lib', $androidJar,
    '--min-api', '26',
    '--output', "$work\dex",
    "$work\app.jar"
)
Invoke-Checked "$Jdk\bin\jar.exe" @('uf', "$work\base.apk", '-C', "$work\dex", 'classes.dex')
Invoke-Checked "$BuildTools\zipalign.exe" @('-f', '4', "$work\base.apk", "$work\aligned.apk")

if (!(Test-Path -LiteralPath $key)) {
    Invoke-Checked "$Jdk\bin\keytool.exe" @(
        '-genkeypair',
        '-keystore', $key,
        '-storepass', 'android',
        '-keypass', 'android',
        '-alias', 'deskradardebug',
        '-dname', 'CN=DeskRadar Local Debug',
        '-keyalg', 'RSA',
        '-keysize', '2048',
        '-validity', '10000'
    )
}

$apk = "$out\DeskRadar-Guard.apk"
$signer = "$BuildTools\lib\apksigner.jar"
Invoke-Checked "$Jdk\bin\java.exe" @(
    '-jar', $signer, 'sign',
    '--ks', $key,
    '--ks-key-alias', 'deskradardebug',
    '--ks-pass', 'pass:android',
    '--key-pass', 'pass:android',
    '--out', "$work\signed.apk",
    "$work\aligned.apk"
)
Invoke-Checked "$Jdk\bin\java.exe" @('-jar', $signer, 'verify', '--verbose', "$work\signed.apk")
Copy-Item -LiteralPath "$work\signed.apk" -Destination $apk -Force
Remove-Item -LiteralPath $work -Recurse -Force
Get-Item -LiteralPath $apk | Select-Object FullName, Length, LastWriteTime
Get-FileHash -LiteralPath $apk -Algorithm SHA256
