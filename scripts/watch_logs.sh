#!/usr/bin/env bash
set -euo pipefail

CLEAR_LOGS=false
SAVE_LOGS=false

for arg in "$@"; do
    case "$arg" in
        --clear) CLEAR_LOGS=true ;;
        --save)  SAVE_LOGS=true ;;
        -h|--help)
            echo "Usage: $0 [--clear] [--save]"
            echo "  --clear   Clear logcat buffers on both phones before streaming"
            echo "  --save    Save combined output to bridge_logs.txt"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 1
            ;;
    esac
done

detect_serial() {
    local model_pattern="$1"
    local fallback="$2"
    local found
    found=$(adb devices -l | awk -v pat="$model_pattern" '$2 == "device" && $0 ~ pat {print $1; exit}')
    if [[ -n "$found" ]]; then
        echo "$found"
    else
        echo "$fallback"
    fi
}

S8_SERIAL=$(detect_serial "SM_G955F" "ce031713201a0c0b03")
S26_SERIAL=$(detect_serial "SM_S948B" "RFGL40GNG8Y")

echo "S8+ Host serial:    $S8_SERIAL"
echo "S26 Client serial:  $S26_SERIAL"

if [[ "$CLEAR_LOGS" == true ]]; then
    adb -s "$S8_SERIAL" logcat -c || true
    adb -s "$S26_SERIAL" logcat -c || true
    echo "Cleared logcat buffers on both devices."
fi

HOST_FILTERS="HostService:V HostTransportServer:V HostAudioEngine:V CallController:V SmsReceiver:V AndroidRuntime:E AudioFlinger:E *:S"
CLIENT_FILTERS="ClientService:V HybridTransportClient:V TelecomBridge:V BridgeConnectionService:V ClientAudioEngine:V AndroidRuntime:E AudioFlinger:E *:S"

GREEN='\033[0;32m'
CYAN='\033[0;36m'
RESET='\033[0m'

PIDS=()
cleanup() {
    for pid in "${PIDS[@]:-}"; do
        kill "$pid" 2>/dev/null || true
    done
}
trap cleanup INT TERM EXIT

stream_logs() {
    (
        # shellcheck disable=SC2086
        adb -s "$S8_SERIAL" logcat -v time $HOST_FILTERS 2>&1 \
            | sed -u "s/^/$(printf "${GREEN}[S8+ HOST]${RESET} ")/"
    ) &
    PIDS+=($!)

    (
        # shellcheck disable=SC2086
        adb -s "$S26_SERIAL" logcat -v time $CLIENT_FILTERS 2>&1 \
            | sed -u "s/^/$(printf "${CYAN}[S26 CLIENT]${RESET} ")/"
    ) &
    PIDS+=($!)

    wait
}

if [[ "$SAVE_LOGS" == true ]]; then
    echo "Streaming logs (saving to bridge_logs.txt). Press Ctrl+C to stop."
    stream_logs | tee bridge_logs.txt
else
    echo "Streaming logs. Press Ctrl+C to stop."
    stream_logs
fi
