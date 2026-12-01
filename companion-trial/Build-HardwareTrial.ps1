param(
    [Parameter(Mandatory)][string] $AndroidJar,
    [Parameter(Mandatory)][string] $BuildTools,
    [Parameter(Mandatory)][string] $D8Jar,
    [Parameter(Mandatory)][string] $NativeBaselineApk,
    [Parameter(Mandatory)][string] $TrialKey,
    [Parameter(Mandatory)][string] $OutputDirectory
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$platform = (Resolve-Path -LiteralPath $AndroidJar).Path
$tools = (Resolve-Path -LiteralPath $BuildTools).Path
$d8 = (Resolve-Path -LiteralPath $D8Jar).Path
$key = (Resolve-Path -LiteralPath $TrialKey).Path
$app = (Resolve-Path "$PSScriptRoot/../app/src/main").Path
$work = (New-Item -ItemType Directory -Path $OutputDirectory).FullName
$gen = (New-Item -ItemType Directory -Path "$work/generated").FullName
$classes = (New-Item -ItemType Directory -Path "$work/classes").FullName
$dex = (New-Item -ItemType Directory -Path "$work/dex").FullName
$null = New-Item -ItemType Directory -Path "$work/lib/arm64-v8a"

$package = 'io.moonshot.nativeassistant.hardwaretrial'
$manifest = Get-Content -Raw "$app/AndroidManifest.xml"
$manifest = $manifest.Replace('<manifest ', "<manifest package=`"$package`" ").Replace('${applicationId}', $package)
$manifest = $manifest.Replace('android:name=".', 'android:name="io.moonshot.nativeassistant.')
$manifest.Replace('android:label="Moonshot Assistant"', 'android:label="Moonshot Hardware Trial"') |
    Set-Content "$work/AndroidManifest.xml" -Encoding utf8

& "$tools/aapt2.exe" compile --dir "$app/res" -o "$work/res.zip"
& "$tools/aapt2.exe" link -I $platform --min-sdk-version 33 --target-sdk-version 36 --version-code 1 `
    --manifest "$work/AndroidManifest.xml" --java $gen --custom-package io.moonshot.nativeassistant `
    -A "$app/assets" -o "$work/unsigned.apk" "$work/res.zip"
$sources = @(Get-ChildItem "$app/java", $gen -Recurse -Filter '*.java' | ForEach-Object FullName)
javac --release 17 -cp $platform -d $classes @sources
jar --create --file "$work/classes.jar" -C $classes .
java -cp $d8 com.android.tools.r8.D8 --lib $platform --min-api 33 --output $dex "$work/classes.jar"

$native = 'lib/arm64-v8a/libmicrowakeword.so'
$baseline = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $NativeBaselineApk).Path)
try {
    $library = $baseline.GetEntry($native)
    if (!$library) { throw 'Baseline APK is missing its arm64 wake engine' }
    [IO.Compression.ZipFileExtensions]::ExtractToFile($library, "$work/$native")
} finally {
    $baseline.Dispose()
}
jar --update --no-compress --file "$work/unsigned.apk" -C $dex classes.dex -C $work $native
& "$tools/zipalign.exe" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
$apk = "$work/Moonshot-Hardware-Trial.apk"
java -jar "$tools/lib/apksigner.jar" sign --ks $key --ks-pass pass:android --out $apk "$work/aligned.apk"
java -jar "$tools/lib/apksigner.jar" verify --print-certs $apk
Get-FileHash $apk
