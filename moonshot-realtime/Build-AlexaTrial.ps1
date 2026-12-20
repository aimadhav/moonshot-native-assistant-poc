param(
    [Parameter(Mandatory)] [string] $AndroidSdk,
    [Parameter(Mandatory)] [string] $Gradle
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$tools = Join-Path $PSScriptRoot '.tools'
$probe = Join-Path (Split-Path $PSScriptRoot) 'qualcomm-dsp-probe'
$checkpoint = Join-Path $probe 'out/checkpoints/alexa-both-screens-2026-12-02'
$revision = 'cf3f32a4eb12b769e41d6334effb28f36543db30'
$stage = Join-Path $tools 'alexa-trial'
$export = Join-Path $stage 'source'
$assets = Join-Path $stage 'assets/alexa'
$stubs = Join-Path $stage 'stub-classes'
New-Item -ItemType Directory -Force $export,$assets,$stubs | Out-Null

git -C $probe archive --format=tar --output="$stage/probe.tar" $revision app/src/main/java app/src/main/res framework-stubs/src/main/java
tar.exe -xf "$stage/probe.tar" -C $export
Copy-Item -LiteralPath "$checkpoint/StockEvidence.java" -Destination "$export/app/src/main/java/io/moonshot/dspprobe/StockEvidence.java" -Force
foreach ($name in 'stage','recognition') {
    if ($name -eq 'stage') {
        $asset = 'factory-alexa-first-stage.bin'
        $expected = '23f4703cbf8542bbd04e99f97597b37d371c5b6cdd5602b6794345c27dea5ad1'
        $destination = 'first-stage.bin'
    } else {
        $asset = 'factory-alexa-recognition.bin'
        $expected = '5d6c63e071f08e7f1f4ca760005acfad86a027ed5c32b789efa6f3fe889f970e'
        $destination = 'recognition.bin'
    }
    if ((Get-FileHash -LiteralPath "$checkpoint/$asset" -Algorithm SHA256).Hash -ne $expected) {
        throw "Unexpected Alexa checkpoint asset: $asset"
    }
    Copy-Item -LiteralPath "$checkpoint/$asset" -Destination "$assets/$destination" -Force
}

$file = "$export/app/src/main/java/io/moonshot/dspprobe/ProbeInstrumentation.java"
$detector = [IO.File]::ReadAllText($file)
$detector = [regex]::Replace($detector, '(?s)            if \(replyTrial\s+&& context\.checkSelfPermission\(MOONSHOT_WAKE_PERMISSION\).*?\n            \}\r?\n', '')
$detector = $detector.Replace('context.registerReceiver(stopReceiver, new IntentFilter(STOP_ACTION), MOONSHOT_WAKE_PERMISSION,', 'context.registerReceiver(stopReceiver, new IntentFilter(STOP_ACTION), null,')
$detector = $detector.Replace('null, Context.RECEIVER_EXPORTED);', 'null, Context.RECEIVER_NOT_EXPORTED);')
$detector = $detector.Replace('"android.permission.RECORD_AUDIO", "android.permission.CAPTURE_AUDIO_HOTWORD");',
    '"android.permission.CAPTURE_AUDIO_HOTWORD");')
$detector = $detector.Replace('long duration = companionTrial ? 120000 : 60000;',
    'long duration = openEnded ? 140_000 : companionTrial ? 120_000 : 60_000;')
$detector = $detector.Replace('                        eventReady.acquire();',
    '                        if ("true".equals(args.getString("alexaContinuous"))) {
                            eventReady.acquire();
                        } else if (!eventReady.tryAcquire(Math.max(0, stopAt - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS)) {
                            stopRequested = true;
                            log("ALEXA_TRIAL_LEASE_ENDED");
                        }')
$detector = [regex]::Replace($detector, '(?s)        File file = new File\(context.getFilesDir\(\), path\);.*?byte\[\] bytes = Files.readAllBytes\(file.toPath\(\)\);',
    '        byte[] bytes;
        try (var input = context.getAssets().open("alexa/" + path)) {
            bytes = input.readAllBytes();
        }')
$replacement = Get-Content -Raw -LiteralPath "$PSScriptRoot/AlexaDispatch.java.inc"
$detector = [regex]::Replace($detector, '(?s)    private void dispatchMoonshotReply\(\) \{.*?(?=    private static void log\()', [System.Text.RegularExpressions.MatchEvaluator]{ param($match) $replacement + [Environment]::NewLine })
if ($detector -notmatch 'ConversationService\.startFromHardwareWake' -or
    $detector -notmatch 'getAssets\(\)\.open' -or
    $detector -notmatch 'ALEXA_TRIAL_LEASE_ENDED' -or
    $detector -match '"android.permission.RECORD_AUDIO", "android.permission.CAPTURE_AUDIO_HOTWORD"' -or
    $detector -match 'context\.checkSelfPermission\(MOONSHOT_WAKE_PERMISSION\)') {
    throw 'Could not apply the realtime handoff to the pinned probe.'
}
[IO.File]::WriteAllText($file, $detector)

$servicePath = "$export/app/src/main/java/io/moonshot/dspprobe/ProbeService.java"
$service = [IO.File]::ReadAllText($servicePath)
$service = $service.Replace('import android.service.voice.VoiceInteractionService;', 'import android.service.voice.VoiceInteractionService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import io.moonshot.realtime.ConversationService;')
$service = $service.Replace('    static volatile ProbeService active;', '    private final ServiceConnection realtime = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName component, IBinder binder) {}
        @Override public void onServiceDisconnected(ComponentName component) {}
    };
    private boolean realtimeBound;

    static volatile ProbeService active;')
$service = $service.Replace('        active = this;', '        active = this;
        if (!realtimeBound) {
            realtimeBound = bindService(new Intent(this, ConversationService.class), realtime, Context.BIND_AUTO_CREATE);
        }')
$service = $service.Replace('        active = null;', '        if (realtimeBound) {
            unbindService(realtime);
            realtimeBound = false;
        }
        active = null;')
if ($service -notmatch 'bindService\(new Intent\(this, ConversationService.class\)') {
    throw 'Could not attach App Server warmup to the pinned voice interaction service.'
}
[IO.File]::WriteAllText($servicePath, $service)

$env:ANDROID_HOME = (Resolve-Path -LiteralPath $AndroidSdk).Path
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = Join-Path $tools 'gradle'
$stub = "$export/framework-stubs/src/main/java/android/service/voice/AlwaysOnHotwordDetector.java"
javac --release 17 -cp "$env:ANDROID_HOME/platforms/android-36/android.jar" -d $stubs $stub
jar --create --file "$stage/framework-stubs.jar" -C $stubs .
$sourceProperties = "$stage/sources"
New-Item -ItemType Directory -Force "$sourceProperties/java","$sourceProperties/res","$sourceProperties/assets" | Out-Null
Copy-Item "$export/app/src/main/java/*" "$sourceProperties/java" -Recurse -Force
Copy-Item "$export/app/src/main/res/*" "$sourceProperties/res" -Recurse -Force
Copy-Item "$stage/assets/*" "$sourceProperties/assets" -Recurse -Force
Copy-Item -LiteralPath "$stage/framework-stubs.jar" -Destination "$sourceProperties/framework-stubs.jar" -Force
& $Gradle -p $PSScriptRoot --offline --no-daemon "-PcodexRuntimeDir=$tools/runtime" "-PalexaSourcesDir=$sourceProperties" assembleAlexaTrial

$apk = Join-Path $PSScriptRoot 'app/build/outputs/apk/alexaTrial/app-alexaTrial.apk'
Get-FileHash -LiteralPath $apk -Algorithm SHA256
