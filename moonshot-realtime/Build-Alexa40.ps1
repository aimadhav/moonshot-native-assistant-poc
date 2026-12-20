param([ValidateSet(40,70)][int]$Threshold = 40, [switch]$RepeatBack, [switch]$FastSearch, [switch]$RelayLab)
if ($RepeatBack -and $FastSearch) { throw 'Select only one test mode' }
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$tools = Join-Path $PSScriptRoot '.tools'
$stage = Join-Path $tools "alexa$Threshold"
New-Item -ItemType Directory -Force $stage | Out-Null
# Reuse the staged Moonshot handoff without editing the stock checkpoint or DSP project.
Copy-Item "$tools/alexa-trial/sources/*" $stage -Recurse -Force
$asset = "$stage/assets/alexa/recognition.bin"
$profile = "$stage/java/io/moonshot/dspprobe/StockEvidence.java"
$original = '5d6c63e071f08e7f1f4ca760005acfad86a027ed5c32b789efa6f3fe889f970e'
$updated = 'a2a8c594a032f6d8bb029990de5cbc107384a0b7b8256eae6c8a38d5af63db91'
if ($Threshold -eq 70) { $updated = '49d1c674e29fa230a620d603e810136df3e1de0d62ac843260802bac414ce558' }
$config = [IO.File]::ReadAllBytes($asset)
$java = [IO.File]::ReadAllText($profile)
if ((Get-FileHash $asset).Hash -ne $original -or $config.Length -ne 5616 -or $config[24] -ne 10 -or
    !$java.Contains($original) -or !$java.Contains('CONFIDENCE = 10;') -or !$java.Contains('PHRASE = "Alexa";')) {
    throw 'Expected the verified Alexa threshold 10 profile'
}
$config[24] = $Threshold
[IO.File]::WriteAllBytes($asset, $config)
if ((Get-FileHash $asset).Hash -ne $updated) { throw 'Unexpected Alexa configuration' }
$java = $java.Replace($original,$updated).Replace('CONFIDENCE = 10;', "CONFIDENCE = $Threshold;")
[IO.File]::WriteAllText($profile,$java)
$env:ANDROID_HOME = "$tools/android-sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = "$tools/rtp-android-home"
$env:GRADLE_USER_HOME = "$tools/gradle"
$gradle = (Resolve-Path "$HOME/.gradle/wrapper/dists/gradle-8.14.3-bin/*/gradle-8.14.3/bin/gradle.bat").Path
$extra = @()
if ($RelayLab) {
    if (!$FastSearch -or $Threshold -ne 70) { throw 'Relay lab requires FastSearch 70' }
    $extra = @('-PrelayLab=true')
}
& $gradle -p $PSScriptRoot --offline --no-daemon "-PcodexRuntimeDir=$tools/runtime" "-PalexaSourcesDir=$stage" "-PrepeatBack=$($RepeatBack.IsPresent)" "-PfastSearch=$($FastSearch.IsPresent)" @extra assembleAlexaColdTrial
