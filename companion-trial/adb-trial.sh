#!/system/bin/sh
# Start in a fresh, shell-owned directory via setsid with all three stdio
# streams redirected. Enrollment cleanup and assistant restoration run here.
set -eu
umask 077
google=com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService
probe=io.moonshot.dspprobe/.ProbeService
instrument=io.moonshot.dspprobe/.ProbeInstrumentation
armWhen=${2:-immediate}
operation=${3:-companion-detect}
limit=${4:-3}
serveSafetySeconds=${5:-0}
case "$armWhen" in immediate|unplugged-dark) ;; *) exit 2 ;; esac
case "$operation" in
    companion-detect|moonshot-reply) ;;
    moonshot-serve) [ "$armWhen" = unplugged-dark ] || exit 2 ;;
    *) exit 2 ;;
esac
case "$limit" in 1|2|3) ;; *) exit 2 ;; esac
case "$serveSafetySeconds" in 0|180) ;; *) exit 2 ;; esac
case "${1:-70}" in
    70) set -- ;;
    60) [ "$operation" = companion-detect ] || exit 2; set -- -e diagnosticConfidence "$1" ;;
    *) exit 2 ;;
esac
voice() { settings --user 0 get secure voice_interaction_service; }
clean_result() {
    grep -qx 'INSTRUMENTATION_CODE: 0' "$1" &&
        ! grep -Eq 'INSTRUMENTATION_RESULT: (error|cleanupError|shortMsg)=' "$1"
}
[ "$(id -u)" = 2000 ] && [ "$(am get-current-user)" = 0 ] || exit 2
[ "$(getprop ro.product.device)" = sky ] && [ "$(getprop ro.build.version.sdk)" = 33 ] || exit 2
[ "$(getprop ro.build.version.incremental)" = V14.0.7.0.TMWINXM ] || exit 2
[ "$(voice)" = "$google" ] && [ "$(settings get global adb_wifi_enabled)" = 0 ] || exit 2
[ "$(cmd role get-role-holders --user 0 android.app.role.ASSISTANT)" = com.google.android.googlequicksearchbox ] || exit 2
[ ! -e journal ] || exit 2
uuid=$(cat /proc/sys/kernel/random/uuid)
id=$((10000 + $(od -An -N2 -tu2 /dev/urandom)))
printf 'id=%s uuid=%s original=%s\n' "$id" "$uuid" "$google" >journal
staged=0
selected=0
logger=
watcher=
begin=$(date '+%m-%d %H:%M:%S.000')
finish() {
    status=$?
    cleanupState=not-needed
    if [ "$staged" = 1 ]; then cleanupState=pending; fi
    trap - EXIT HUP INT TERM
    set +e
    if [ -s watcher-pid ]; then kill "$(cat watcher-pid)" 2>/dev/null; fi
    if [ -n "$watcher" ]; then kill "$watcher" 2>/dev/null; fi
    if [ "$selected" = 1 ] && [ "$(voice)" = "$probe" ]; then
        if [ "$staged" = 1 ]; then
            if clean_result result; then
                cleanupState=verified
            else
                timeout 25 am instrument --user 0 --no-hidden-api-checks -w -e operation cleanup \
                    -e testId "$id" -e testUuid "$uuid" "$instrument" >recovery 2>&1
                if clean_result recovery; then cleanupState=verified; else status=1; fi
            fi
        fi
        settings --user 0 put secure voice_interaction_service "$google"
    fi
    [ "$(voice)" = "$google" ] || status=1
    printf 'cleanup=%s\nfinalService=%s status=%s\n' "$cleanupState" "$(voice)" "$status" >>journal
    if [ -n "$logger" ]; then kill "$logger" 2>/dev/null; fi
    dumpsys -t 4 soundtrigger_middleware | grep -F 'packageName: io.moonshot.dspprobe,' | cut -c1-680 >middleware
    logcat -d -b main -b system -T "$begin" -s MoonshotDspProbe:I MoonshotCompanion:I >probe-log
    exit "$status"
}
trap finish EXIT
trap 'exit 1' HUP INT TERM
if [ "$armWhen" = unplugged-dark ]; then
    # Poll only during setup, before touching the assistant or loading a model.
    dumpsys -t 3 battery | grep -q 'USB powered: true' || exit 4
    printf 'waitingFor=unplugged-dark\n' >>journal
    deadline=$(( $(cut -d. -f1 /proc/uptime) + 180 ))
    while :; do
        [ "$(cut -d. -f1 /proc/uptime)" -lt "$deadline" ] || exit 4
        battery=$(dumpsys -t 3 battery)
        if echo "$battery" | grep -q 'USB powered: false' &&
                echo "$battery" | grep -q 'AC powered: false' &&
                echo "$battery" | grep -q 'Wireless powered: false' &&
                dumpsys -t 3 power | grep -q 'mWakefulness=Asleep'; then break; fi
        sleep 0.5
    done
    [ "$(voice)" = "$google" ] && [ "$(settings get global adb_wifi_enabled)" = 0 ] || exit 4
    printf 'unpluggedDarkAt=%s\n' "$(date '+%F %T')" >>journal
    begin=$(date '+%m-%d %H:%M:%S.000')
fi
logcat -T "$begin" -b main -b system -v threadtime -f trace -r 3072 -n 1 PAL:I MoonshotDspProbe:I MoonshotCompanion:I \
    LocalDisplayAdapter:I BatteryService:I UsbDeviceManager:I sthal_SoundTriggerSession:V \
    SoundTriggerHelper:I sthal_SoundTriggerDevice:V '*:S' &
logger=$!
selected=1
settings --user 0 put secure voice_interaction_service "$probe"
[ "$(voice)" = "$probe" ]
# The outgoing Google service may still be asynchronously unloading.
attempt=0
while :; do
    dumpsys -t 3 soundtrigger_middleware | sed -n '/^Module 0$/,$p' | cut -c1-250 >module-before
    grep -q 'implementor: QUALCOMM' module-before || exit 3
    if ! grep -Eq '^[[:space:]]*[0-9]+[[:space:]]+(ACTIVE|LOADED|INACTIVE|PREEMPTED)[[:space:]]' module-before; then break; fi
    attempt=$((attempt+1))
    [ "$attempt" -lt 10 ] || exit 3
    sleep 0.5
done
: >result
# Use an ordinary file. MIUI disallows shell-created FIFOs in this directory.
(
    logcat -T "$begin" -m 1 -e 'ssrHandlingLoop: .*state 0, prev state 1' -s PAL:I >ssr-monitor &
    child=$!
    echo "$child" >watcher-pid
    trap 'kill "$child" 2>/dev/null; exit 0' TERM INT HUP
    wait "$child"
    if grep 'ssrHandlingLoop:' ssr-monitor >ssr-match; then
        mv ssr-match ssr
        am force-stop --user 0 io.moonshot.dspprobe
    fi
) &
watcher=$!
staged=1
set -- am instrument --user 0 --no-hidden-api-checks -w -e operation "$operation" \
    -e testId "$id" -e testUuid "$uuid" -e maxDetections "$limit" "$@" "$instrument"
if [ "$operation" = moonshot-serve ]; then
    if [ "$serveSafetySeconds" = 0 ]; then
        "$@" >result 2>&1
    elif ! timeout "$serveSafetySeconds" "$@" >result 2>&1; then
        am force-stop --user 0 io.moonshot.dspprobe
        exit 1
    fi
    grep -qx 'INSTRUMENTATION_RESULT: operatorStopped=true' result
else
    timeout 155 "$@" >result 2>&1
fi
clean_result result && [ ! -e ssr ]
