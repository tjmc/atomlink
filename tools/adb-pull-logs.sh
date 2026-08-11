#!/usr/bin/env bash
# adb-pull-logs.sh — Pull JSONL log files from the Atom 2 Android bridge APK.
#
# Usage:
#   adb-pull-logs [OPTIONS]
#
# Options:
#   --mission    Pull only mission-*.jsonl logs
#   --mavlink    Pull only mavlink-*.jsonl logs
#   --aoa-raw    Pull only aoa-raw-*.jsonl logs
#   --all        Pull all JSONL files (not just latest per type)
#   --list         List available logs on device without pulling
#   --logcat                  Explicitly include logcat (default behavior; kept for compatibility)
#   --skip-logcat             Skip logcat capture
#   --skip-dispatch-analysis  Skip MAVLink dispatch/ACK anomaly analysis
#   --output DIR              Output directory (default: ./logs/)
#   --help                    Show this help message
#
# Examples:
#   adb-pull-logs                    # Pull all latest logs + logcat to ./logs/
#   adb-pull-logs --mission          # Pull only mission logs + logcat
#   adb-pull-logs --logcat           # Explicit compatibility form; same as default
#   adb-pull-logs --skip-logcat      # Pull JSONL logs only, skip logcat
#   adb-pull-logs --all --output /tmp/session1
#   adb-pull-logs --list
#
# Notes:
#   Logcat is fetched by default. `--logcat` is accepted as a no-op compatibility
#   flag to match older docs/skills that documented opt-in logcat capture.

set -euo pipefail

PACKAGE="com.atomlink.aoabridge"
REMOTE_DIR="/data/data/${PACKAGE}/files/logs"
OUTPUT_DIR="./logs"
PULL_MISSION=true
PULL_MAVLINK=true
PULL_AOA_RAW=true
PULL_ALL=false
LIST_ONLY=false
PULL_LOGCAT=true
ANALYZE_DISPATCH=true
TYPE_FILTER_SPECIFIED=false
PULLED_MAVLINK_FILES=()

usage() {
    cat <<EOF
Usage: $(basename "$0") [OPTIONS]

Pull JSONL log files from the Atom 2 Android bridge APK (${PACKAGE}).

Options:
  --mission      Pull only mission-*.jsonl logs
  --mavlink      Pull only mavlink-*.jsonl logs
  --aoa-raw      Pull only aoa-raw-*.jsonl logs
  --all          Pull all JSONL files (not just latest per type)
  --list         List available logs on device without pulling
  --logcat                  Explicitly include logcat (default behavior; kept for compatibility)
  --skip-logcat             Skip logcat capture
  --skip-dispatch-analysis  Skip MAVLink dispatch/ACK anomaly analysis
  --output DIR              Output directory (default: ./logs/)
  --help                    Show this help message

Log files:
  mission-*.jsonl   Mission events, telemetry snapshots
  mavlink-*.jsonl   MAVLink messages (TX/RX)
  aoa-raw-*.jsonl   Raw AoA frames with hex payload
  logcat-*.txt      Phone/app/system logs (fetched by default)
EOF
    exit 0
}

select_log_type() {
    if [[ "$TYPE_FILTER_SPECIFIED" != true ]]; then
        PULL_MISSION=false
        PULL_MAVLINK=false
        PULL_AOA_RAW=false
        TYPE_FILTER_SPECIFIED=true
    fi

    case "$1" in
        mission) PULL_MISSION=true ;;
        mavlink) PULL_MAVLINK=true ;;
        aoa-raw) PULL_AOA_RAW=true ;;
    esac
}

parse_args() {
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --mission)
                select_log_type mission
                shift
                ;;
            --mavlink)
                select_log_type mavlink
                shift
                ;;
            --aoa-raw)
                select_log_type aoa-raw
                shift
                ;;
            --all)
                PULL_ALL=true
                shift
                ;;
            --list)
                LIST_ONLY=true
                shift
                ;;
            --logcat)
                PULL_LOGCAT=true
                shift
                ;;
            --skip-logcat)
                PULL_LOGCAT=false
                shift
                ;;
            --skip-dispatch-analysis)
                ANALYZE_DISPATCH=false
                shift
                ;;
            --output)
                OUTPUT_DIR="$2"
                shift 2
                ;;
            --help)
                usage
                ;;
            *)
                echo "Error: Unknown option: $1" >&2
                echo "Use --help for usage information." >&2
                exit 1
                ;;
        esac
    done
}

check_adb() {
    if ! command -v adb &>/dev/null; then
        echo "Error: adb not found in PATH" >&2
        exit 1
    fi

    if ! adb devices | awk 'NR > 1 && $2 == "device" { found = 1 } END { exit found ? 0 : 1 }'; then
        echo "Error: No Android device found" >&2
        echo "Connect your phone and enable USB debugging." >&2
        exit 1
    fi
}

list_logs() {
    echo "Available logs on device:"
    echo ""
    adb shell run-as "${PACKAGE}" ls -la "${REMOTE_DIR}" 2>/dev/null || {
        echo "Error: Cannot access logs directory" >&2
        echo "Make sure the bridge APK is installed and has run at least once." >&2
        exit 1
    }
}

pull_latest() {
    local prefix="$1"
    local label="$2"

    # List all files and filter by prefix (Android shell doesn't expand globs reliably)
    local file
    file=$(adb shell run-as "${PACKAGE}" ls -1 "${REMOTE_DIR}" 2>/dev/null | grep "^${prefix}" | sort | tail -1 || true)

    if [[ -z "$file" ]]; then
        echo "  No ${label} logs found"
        return
    fi

    local dest="${OUTPUT_DIR}/${file}"
    echo "  Pulling ${file} -> ${dest}"
    adb shell run-as "${PACKAGE}" cat "${REMOTE_DIR}/${file}" < /dev/null > "$dest"
    echo "    $(wc -c < "$dest") bytes, $(wc -l < "$dest") lines"
    if [[ "$file" == mavlink-* ]]; then
        PULLED_MAVLINK_FILES+=("$dest")
    fi
}

pull_all_files() {
    echo "Pulling all JSONL files..."
    local count=0
    local file_list

    # Save file list to temp file to avoid adb consuming stdin from while loop
    file_list=$(mktemp)
    adb shell run-as "${PACKAGE}" ls -1 "${REMOTE_DIR}" 2>/dev/null | grep -E '\.jsonl$' > "$file_list" || true

    if [[ ! -s "$file_list" ]]; then
        echo "  No JSONL files found"
        rm -f "$file_list"
        return
    fi

    while IFS= read -r file; do
        [[ -z "$file" ]] && continue
        local dest="${OUTPUT_DIR}/${file}"
        echo "  Pulling ${file} -> ${dest}"
        # Use < /dev/null to prevent adb from consuming stdin of the while loop
        adb shell run-as "${PACKAGE}" cat "${REMOTE_DIR}/${file}" < /dev/null > "$dest"
        echo "    $(wc -c < "$dest") bytes, $(wc -l < "$dest") lines"
        if [[ "$file" == mavlink-* ]]; then
            PULLED_MAVLINK_FILES+=("$dest")
        fi
        count=$((count + 1))
    done < "$file_list"

    rm -f "$file_list"
    echo "  Pulled ${count} files"
}

pull_logcat() {
    local timestamp
    timestamp=$(date +%H%M%S)
    local dest="${OUTPUT_DIR}/logcat-${timestamp}.txt"
    echo "  Pulling logcat -> ${dest}"
    adb logcat -d -v threadtime < /dev/null > "$dest" 2>/dev/null || {
        echo "  Warning: logcat dump failed" >&2
        rm -f "$dest"
        return
    }
    echo "    $(wc -c < "$dest") bytes, $(wc -l < "$dest") lines"
}

find_dispatch_analyzer() {
    if [[ -n "${MAVLINK_DISPATCH_ANALYZER:-}" && -f "${MAVLINK_DISPATCH_ANALYZER}" ]]; then
        printf '%s\n' "${MAVLINK_DISPATCH_ANALYZER}"
        return 0
    fi

    local script_dir
    script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
    local candidates=(
        "${script_dir}/../../atomlink_python/tools/analyze_mavlink_dispatch.py"
    )
    local candidate
    for candidate in "${candidates[@]}"; do
        if [[ -f "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

analyze_mavlink_dispatch_logs() {
    if [[ "$ANALYZE_DISPATCH" != true ]]; then
        return
    fi

    local analyzer
    if ! analyzer=$(find_dispatch_analyzer); then
        echo "MAVLink dispatch analyzer not found; skipping."
        echo "Set MAVLINK_DISPATCH_ANALYZER=/path/to/analyze_mavlink_dispatch.py to enable it."
        return
    fi

    if [[ ${#PULLED_MAVLINK_FILES[@]} -eq 0 ]]; then
        return
    fi

    local files=("${PULLED_MAVLINK_FILES[@]}")

    echo "Analyzing MAVLink dispatch/ACK anomalies..."
    local anomalies=0
    local file
    for file in "${files[@]}"; do
        echo "  $(basename "$file")"
        set +e
        python3 "$analyzer" "$file"
        local rc=$?
        set -e
        if [[ $rc -eq 1 ]]; then
            anomalies=$((anomalies + 1))
        elif [[ $rc -ne 0 ]]; then
            echo "  Warning: analyzer failed for ${file} (exit ${rc})" >&2
        fi
        echo ""
    done

    if [[ $anomalies -gt 0 ]]; then
        echo "MAVLink dispatch analyzer found anomalies in ${anomalies} file(s)."
        echo "Review the output above; this does not make log pulling fail."
    else
        echo "MAVLink dispatch analyzer found no anomalies."
    fi
}

main() {
    parse_args "$@"
    check_adb

    if [[ "$LIST_ONLY" == true ]]; then
        list_logs
        exit 0
    fi

    mkdir -p "$OUTPUT_DIR"

    echo "Pulling logs from ${PACKAGE}..."
    echo "Output: ${OUTPUT_DIR}"
    echo ""

    if [[ "$PULL_ALL" == true ]]; then
        pull_all_files
    else
        [[ "$PULL_MISSION" == true ]] && pull_latest "mission-" "mission"
        [[ "$PULL_MAVLINK" == true ]] && pull_latest "mavlink-" "MAVLink"
        [[ "$PULL_AOA_RAW" == true ]] && pull_latest "aoa-raw-" "AoA raw"
    fi

    echo ""
    if [[ "$PULL_LOGCAT" == true ]]; then
        echo "Pulling phone logcat..."
        pull_logcat
        echo ""
    fi

    analyze_mavlink_dispatch_logs
    echo ""

    echo "Logs pulled to: ${OUTPUT_DIR}"
}

main "$@"
