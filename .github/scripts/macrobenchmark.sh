#!/usr/bin/env bash
# Macrobenchmark CI driver for SonicPulse.
# Boots a headless KVM emulator, waits for boot, then runs the connected
# Macrobenchmark suite (cold startup + Home/Library scroll frame timing).
# Every line of output is captured to bench.log, and any failure is surfaced
# as a GitHub check annotation + step summary so it is readable via the API.
set -u

LOG=bench.log
: >"$LOG"

log() { printf '%s\n' "$*" | tee -a "$LOG"; }

fail() {
  log "FAILED: $*"
  REASON="$*" python3 - <<'PYEOF'
import os
reason = os.environ.get('REASON', 'unknown failure')
try:
    lines = open('bench.log', errors='replace').read().splitlines()
except OSError:
    lines = []
msg = '\n'.join([l for l in lines if l.strip()])
if not msg.strip():
    msg = reason
if len(msg) > 6000:
    msg = '...(truncated)...\n' + msg[-6000:]
esc = msg.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
print(f"::error title=Macrobenchmark failed::{esc}")
summary = os.environ.get('GITHUB_STEP_SUMMARY')
if summary:
    with open(summary, 'a') as f:
        f.write('### Macrobenchmark failed\n\n```\n' + msg + '\n```\n')
PYEOF
  exit 1
}

# ---- Preflight -------------------------------------------------------------
log "== Preflight =="
log "date: $(date -u +%FT%TZ)"
log "PATH=$PATH"
log "android env: $(env | grep -i '^ANDROID' | tr '\n' ' ' || echo none)"

if [ ! -e /dev/kvm ]; then
  log "/dev/kvm listing:"
  ls -la /dev/kvm 2>&1 | tee -a "$LOG" || true
  log "cpu virtualization flags: $(grep -c -E 'vmx|svm' /proc/cpuinfo 2>/dev/null || echo 0)"
  fail "/dev/kvm is not present on this runner - hardware acceleration unavailable"
fi
ls -l /dev/kvm | tee -a "$LOG"

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
export ANDROID_HOME
export ANDROID_SDK_ROOT="$ANDROID_HOME"
log "ANDROID_HOME=$ANDROID_HOME"
log "sdk dir exists: $([ -d "$ANDROID_HOME" ] && echo yes || echo NO)"
ls "$ANDROID_HOME" 2>&1 | head -n 20 | tee -a "$LOG" || true

find_tool() {
  # find_tool <relative/path-to-binary>
  local found
  found="$(find "$ANDROID_HOME/$1" -maxdepth 3 -name "$(basename "$1")" -type f 2>/dev/null | head -n1)"
  if [ -z "$found" ]; then
    found="$(command -v "$(basename "$1")" 2>/dev/null || true)"
  fi
  printf '%s' "$found"
}

SDKMANAGER="$(find_tool cmdline-tools/latest/bin/sdkmanager)"
AVDMANAGER="$(find_tool cmdline-tools/latest/bin/avdmanager)"
ADB="$(find_tool platform-tools/adb)"
EMULATOR="$ANDROID_HOME/emulator/emulator"
log "sdkmanager='$SDKMANAGER' avdmanager='$AVDMANAGER' adb='$ADB'"

[ -n "$SDKMANAGER" ] || fail "sdkmanager not found (looked in $ANDROID_HOME/cmdline-tools and PATH)"
[ -n "$AVDMANAGER" ] || fail "avdmanager not found (looked in $ANDROID_HOME/cmdline-tools and PATH)"
[ -n "$ADB" ] || fail "adb not found (looked in $ANDROID_HOME/platform-tools and PATH)"
if [ ! -x "$EMULATOR" ]; then
  EMULATOR="$(command -v emulator 2>/dev/null || true)"
fi
if [ -z "$EMULATOR" ] || [ ! -x "$EMULATOR" ]; then
  log "== Installing emulator package =="
  yes | "$SDKMANAGER" --install emulator 2>&1 | tee -a "$LOG" || true
  if [ -x "$ANDROID_HOME/emulator/emulator" ]; then
    EMULATOR="$ANDROID_HOME/emulator/emulator"
  else
    EMULATOR="$(command -v emulator 2>/dev/null || true)"
  fi
fi
[ -n "$EMULATOR" ] && [ -x "$EMULATOR" ] || fail "emulator binary not found at $ANDROID_HOME/emulator/emulator (install failed)"
log "emulator=$EMULATOR"

# ---- System image ----------------------------------------------------------
IMAGE="system-images;android-30;google_apis;x86_64"
if [ ! -d "$ANDROID_HOME/system-images/android-30/google_apis/x86_64" ]; then
  log "== Installing $IMAGE =="
  yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
  "$SDKMANAGER" --install "$IMAGE" 2>&1 | tee -a "$LOG" || fail "system image install failed"
else
  log "== System image already installed =="
fi

# ---- AVD -------------------------------------------------------------------
AVD_NAME="sonicpulse-bench30"
if ! "$AVDMANAGER" list avd 2>/dev/null | grep -q "$AVD_NAME"; then
  log "== Creating AVD $AVD_NAME =="
  echo no | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$IMAGE" --force 2>&1 | tee -a "$LOG" \
    || fail "AVD creation failed"
fi

# ---- Boot ------------------------------------------------------------------
log "== Booting emulator (headless) =="
adb_kill() { "$ADB" emu kill >/dev/null 2>&1 || true; }
trap adb_kill EXIT

"$ADB" start-server >>"$LOG" 2>&1 || true
nohup "$EMULATOR" -avd "$AVD_NAME" -no-window -gpu swiftshader_indirect -noaudio \
  -no-boot-anim -no-snapshot -camera-back none -camera-front none \
  >>emulator.log 2>&1 &
EMULATOR_PID=$!
log "emulator pid=$EMULATOR_PID"

"$ADB" wait-for-device >>"$LOG" 2>&1 || true
BOOT_DEADLINE=$(( $(date +%s) + 300 ))
BOOTED=0
while [ "$(date +%s)" -lt "$BOOT_DEADLINE" ]; do
  if ! kill -0 "$EMULATOR_PID" 2>/dev/null; then
    log "== emulator.log tail =="
    tail -n 60 emulator.log 2>/dev/null | tee -a "$LOG"
    fail "emulator process exited before boot completed"
  fi
  BOOT="$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [ "$BOOT" = "1" ]; then
    BOOTED=1
    break
  fi
  sleep 3
done
if [ "$BOOTED" != "1" ]; then
  log "== emulator.log tail =="
  tail -n 60 emulator.log 2>/dev/null | tee -a "$LOG"
  "$ADB" devices -l 2>&1 | tee -a "$LOG"
  fail "emulator did not finish booting within 300s"
fi
log "== Emulator booted =="

# Disable animations for stable frame timing
"$ADB" shell settings put global window_animation_scale 0 >>"$LOG" 2>&1 || true
"$ADB" shell settings put global transition_animation_scale 0 >>"$LOG" 2>&1 || true
"$ADB" shell settings put global animator_duration_scale 0 >>"$LOG" 2>&1 || true

# ---- Macrobenchmark --------------------------------------------------------
log "== Running :benchmark:connectedBenchmarkAndroidTest =="
./gradlew :benchmark:connectedBenchmarkAndroidTest --no-daemon 2>&1 | tee -a "$LOG"
GRADLE_STATUS=${PIPESTATUS[0]}
if [ "$GRADLE_STATUS" -ne 0 ]; then
  fail "connectedBenchmarkAndroidTest exited with code $GRADLE_STATUS"
fi

log "== Macrobenchmark completed successfully =="
tail -n 40 "$LOG"
exit 0
