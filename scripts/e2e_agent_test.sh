#!/usr/bin/env bash
set -euo pipefail

ADB="${ADB:-/nix/store/zbjj64xbbs0l2q86d5wkv747z893vfy1-androidsdk/bin/adb}"
PROMPT="${1:?Usage: $0 '<prompt>' [model_id] [timeout_sec] [screenshot_out]}"
MODEL_ID="${2:-}"
TIMEOUT_SEC="${3:-95}"
SHOT_OUT="${4:-}"

# Record current agent.log line count and clear previous result marker
START_LINES="$($ADB shell "run-as dev.voicelauncher sh -c 'wc -l < files/agent.log 2>/dev/null || echo 0'" | tr -d '\r\n ')"
$ADB shell "run-as dev.voicelauncher rm -f files/last_e2e_result.json" >/dev/null 2>&1 || true

# Wait up to 8s for AccessibilityService to be bound if app just restarted
sleep 1
for _ in 1 2 3 4 5 6 7; do
  if $ADB shell "dumpsys accessibility | grep -q 'Bound services:.*voicelauncher'" 2>/dev/null; then
    break
  fi
  sleep 1
done

# Ensure device is awake and unlocked before launching test
$ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
if $ADB shell "dumpsys window | grep -Eq 'mDreamingLockscreen=true|isStatusBarKeyguard=true'" 2>/dev/null; then
  echo "LOCKED: Device screen is locked; unlock Pixel 10 before running E2E tests."
  exit 2
fi
$ADB shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
sleep 0.5

# Trigger debug-only agent run via MainActivity Intent
if [[ -n "$MODEL_ID" ]]; then
  $ADB shell am start -n dev.voicelauncher/.MainActivity \
    --es dev.voicelauncher.EXTRA_DEBUG_PROMPT "$PROMPT" \
    --es dev.voicelauncher.EXTRA_DEBUG_MODEL "$MODEL_ID" >/dev/null
else
  $ADB shell am start -n dev.voicelauncher/.MainActivity \
    --es dev.voicelauncher.EXTRA_DEBUG_PROMPT "$PROMPT" >/dev/null
fi

# Wait until last_e2e_result.json appears (or timeout)
DEADLINE=$(( $(date +%s) + TIMEOUT_SEC ))
RESULT=""
while (( $(date +%s) < DEADLINE )); do
  RESULT="$($ADB shell "run-as dev.voicelauncher cat files/last_e2e_result.json 2>/dev/null" | tr -d '\r' || true)"
  if [[ -n "$RESULT" ]]; then
    break
  fi
  sleep 1
done

if [[ -z "$RESULT" ]]; then
  echo "TIMEOUT after ${TIMEOUT_SEC}s — cancelling active agent run"
  $ADB shell am start -n dev.voicelauncher/.MainActivity --ez dev.voicelauncher.EXTRA_DEBUG_STOP true >/dev/null 2>&1 || true
  sleep 2.5
fi

echo "=== E2E RESULT ==="
echo "${RESULT:-<TIMEOUT>}"

echo "=== AGENT LOG (THIS RUN) ==="
$ADB shell "run-as dev.voicelauncher tail -n +$((START_LINES + 1)) files/agent.log 2>/dev/null" | tr -d '\r' || true

echo "=== DEVICE STATE ==="
$ADB shell "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4" | tr -d '\r' || true
$ADB shell "dumpsys media_session | grep -E 'state=PlaybackState|description=' | head -n 6" | tr -d '\r' || true

if [[ -n "$SHOT_OUT" ]]; then
  $ADB exec-out screencap -p > "$SHOT_OUT"
  echo "Screenshot saved: $SHOT_OUT"
fi
