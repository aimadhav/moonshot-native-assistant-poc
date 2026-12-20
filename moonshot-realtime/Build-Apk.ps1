param(
    [Parameter(Mandatory)] [string] $AndroidSdk,
    [Parameter(Mandatory)] [string] $Gradle
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$tools = Join-Path $PSScriptRoot '.tools'
$archive = Join-Path $tools 'android-runtime-candidate.tgz'
$stage = Join-Path $tools 'runtime'
$license = Join-Path $stage 'licenses'
$expected = 'bFHl3o1j9dj+SlZC65IxlQmTEa/17SUfz4e97pqyAoSd966RSKDVPEuct3BLecIBf/g+qVJb2j4IryTZDi62oQ=='
New-Item -ItemType Directory -Force $tools,$license | Out-Null

if (-not (Test-Path -LiteralPath $archive)) {
    $url = 'https://registry.npmjs.org/@mmmbuto/codex-cli-termux/-/codex-cli-termux-0.155.1.tgz'
    curl.exe --fail --location --silent --show-error $url -o "$archive.part"
    Move-Item -LiteralPath "$archive.part" -Destination $archive
}
$stream = [IO.File]::OpenRead($archive)
try {
    $digest = [Convert]::ToBase64String([Security.Cryptography.SHA512]::HashData($stream))
} finally {
    $stream.Dispose()
}
if ($digest -ne $expected) { throw 'Codex runtime archive SHA-512 mismatch.' }

tar.exe -xf $archive -C $tools package/bin/codex.bin package/bin/libc++_shared.so package/LICENSE package/NOTICE
Copy-Item -LiteralPath "$tools/package/bin/codex.bin" -Destination "$stage/libcodex_app_server.so" -Force
Copy-Item -LiteralPath "$tools/package/bin/libc++_shared.so" -Destination $stage -Force
Copy-Item -LiteralPath "$tools/package/LICENSE","$tools/package/NOTICE" -Destination $license -Force

$env:ANDROID_HOME = (Resolve-Path -LiteralPath $AndroidSdk).Path
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = Join-Path $tools 'gradle'
& $Gradle -p $PSScriptRoot --no-daemon "-PcodexRuntimeDir=$stage" assembleDebug

$apk = Join-Path $PSScriptRoot 'app/build/outputs/apk/debug/app-debug.apk'
Get-Item -LiteralPath $apk | Select-Object FullName,Length
Get-FileHash -LiteralPath $apk -Algorithm SHA256
