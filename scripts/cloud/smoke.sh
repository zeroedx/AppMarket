#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_dir=$(cd -- "$script_dir/../.." && pwd)
state_dir=$(realpath -m -- "${APPMARKET_CLOUD_STATE_DIR:-$repo_dir/.gradle/appmarket-cloud}")

if [[ ! -x "$state_dir/xvfb/usr/bin/Xvfb" ]]; then
    printf 'Run %s/install.sh to install Xvfb.\n' "$script_dir" >&2
    exit 1
fi

# Runs share one screenshot and startup log. Serialize checks within this state directory.
exec 9>"$state_dir/smoke.lock"
flock 9
display_dir=$(mktemp -d)
cleanup() {
    if [[ -n ${app_pid:-} ]]; then
        kill "$app_pid" 2>/dev/null || true
        wait "$app_pid" 2>/dev/null || true
    fi
    if [[ -n ${x_pid:-} ]]; then
        kill "$x_pid" 2>/dev/null || true
        wait "$x_pid" 2>/dev/null || true
    fi
    rm -rf -- "$display_dir"
}
trap cleanup EXIT
"$state_dir/xvfb/usr/bin/Xvfb" -displayfd 3 -screen 0 1366x900x24 -nolisten tcp 3>"$display_dir/display" >"$display_dir/xvfb.log" 2>&1 &
x_pid=$!
for _ in {1..50}; do
    [[ -s "$display_dir/display" ]] && break
    kill -0 "$x_pid" 2>/dev/null || { cat "$display_dir/xvfb.log"; exit 1; }
    sleep 0.1
done
if [[ ! -s "$display_dir/display" ]]; then
    cat "$display_dir/xvfb.log" >&2
    exit 1
fi
export DISPLAY=":$(cat "$display_dir/display")"
export SKIKO_RENDER_API=SOFTWARE
mkdir "$display_dir/profile"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Duser.home=$display_dir/profile"
rm -f "$state_dir/smoke.png"
timeout --kill-after=5s 240 "$script_dir/gradle.sh" --no-daemon --max-workers=4 :app:desktop:run > "$state_dir/startup.log" 2>&1 &
app_pid=$!
for _ in {1..240}; do
    if xwininfo -root -tree > "$display_dir/windows" && grep -Fq '"AppMarket"' "$display_dir/windows"; then
        sleep 3
        xwininfo -name AppMarket | grep -E 'Map State: IsViewable'
        import -window AppMarket "$state_dir/smoke.png"
        exit 0
    fi
    kill -0 "$app_pid" 2>/dev/null || break
    sleep 1
done
tail -60 "$state_dir/startup.log"
exit 1
