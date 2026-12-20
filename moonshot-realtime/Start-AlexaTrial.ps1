param(
    [Parameter(Mandatory)] [string] $Serial,
    [Parameter(Mandatory)] [string] $Adb,
    [switch] $Unplugged,
    [switch] $Continuous,
    [switch] $BurstAudio,
    [switch] $ColdDiagnostic
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$tools = Join-Path $PSScriptRoot '.tools'
$probe = Join-Path (Split-Path $PSScriptRoot) 'qualcomm-dsp-probe'
$checkpoint = Join-Path $probe 'out/checkpoints/alexa-both-screens-2026-12-02'
$google = 'com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService'
if ((& $Adb -s $Serial shell settings get secure voice_interaction_service).Trim() -ne $google) {
    throw 'The original Google voice service must be restored before this trial.'
}
$trialPackage = if ($ColdDiagnostic) { 'io.moonshot.realtime.rtpdiagnostic' } else { 'io.moonshot.realtime' }
$instrumentation = & $Adb -s $Serial shell pm list instrumentation $trialPackage
if (-not ($instrumentation -match [regex]::Escape("$trialPackage/io.moonshot.dspprobe.ProbeInstrumentation"))) {
    throw 'Install the combined Moonshot Alexa Trial APK first.'
}
$trial = Get-Content -Raw -LiteralPath "$checkpoint/adb-trial.sh"
$trial = $trial.Replace('probe=io.moonshot.dspprobe/.ProbeService',"probe=$trialPackage/io.moonshot.dspprobe.ProbeService")
$trial = $trial.Replace('instrument=io.moonshot.dspprobe/.ProbeInstrumentation',"instrument=$trialPackage/io.moonshot.dspprobe.ProbeInstrumentation")
$trial = $trial.Replace('am force-stop --user 0 io.moonshot.dspprobe',"am force-stop --user 0 $trialPackage")
$trial = $trial.Replace('packageName: io.moonshot.dspprobe,',"packageName: $trialPackage,")
if (-not $Unplugged) {
    $trial = $trial.Replace('waitingFor=unplugged-dark','waitingFor=usb-connected-dark')
    $trial = $trial.Replace('unpluggedDarkAt=','usbConnectedDarkAt=')
    $trial = $trial.Replace("'USB powered: false'","'USB powered: true'")
}
$trial = $trial.Replace('MoonshotDspProbe:I MoonshotCompanion:I','MoonshotDspProbe:I MoonshotAlexa:I')
if ($Continuous) {
    $trial = $trial.Replace('-e operation "$operation"', '-e operation "$operation" -e alexaContinuous true')
}
if ($BurstAudio) {
    $trial = $trial.Replace('-e operation "$operation"', '-e operation "$operation" -e alexaBurstAudio true')
}
$local = Join-Path $tools 'alexa-realtime-trial.sh'
[IO.File]::WriteAllText($local, $trial.Replace([string][char]13,''))
$directory = '/data/local/tmp/moonshot-alexa-voice-' + (Get-Date -Format yyyyMMdd-HHmmss)
& $Adb -s $Serial shell "mkdir -m 700 $directory"
& $Adb -s $Serial push $local "$directory/trial.sh"
$limit = if ($Continuous) { 0 } else { 180 }
& $Adb -s $Serial shell "cd $directory && (setsid sh ./trial.sh 70 unplugged-dark moonshot-serve 1 $limit </dev/null >runner 2>&1 &)"
$directory | Set-Content -LiteralPath "$tools/alexa-realtime-device-path.txt"
Start-Sleep -Seconds 1
& $Adb -s $Serial shell "cd $directory && cat journal"
