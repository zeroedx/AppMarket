#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_dir=$(cd -- "$script_dir/../.." && pwd)
state_dir=$(realpath -m -- "${APPMARKET_CLOUD_STATE_DIR:-$repo_dir/.gradle/appmarket-cloud}")

cd -- "$repo_dir"
export JAVA_HOME="$state_dir/jdk/usr/lib/jvm/java-21-openjdk-amd64"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$state_dir/gradle}"
export ANDROID_HOME="${ANDROID_HOME:-$state_dir/android-sdk}"
export ANDROID_USER_HOME="${ANDROID_USER_HOME:-$state_dir/android-user}"

if [[ ! -x "$JAVA_HOME/bin/javac" ]]; then
    printf 'Run %s/install.sh to prepare the cloud toolchain.\n' "$script_dir" >&2
    exit 1
fi

# CI mode prevents the repository build logic from rewriting a tracked version file.
export CI=true
proxy_opts=$(python3 - <<'PY'
import os
from urllib.parse import urlparse
for scheme in ("http", "https"):
    value = os.getenv(f"{scheme}_proxy") or os.getenv(f"{scheme.upper()}_PROXY")
    if value:
        proxy = urlparse(value)
        print(f"-D{scheme}.proxyHost={proxy.hostname} -D{scheme}.proxyPort={proxy.port or 80}")
PY
)
jvm_home_opt=
if [[ ! -w "$HOME" ]]; then
    mkdir -p "$state_dir/profile/cache"
    export XDG_CACHE_HOME="${XDG_CACHE_HOME:-$state_dir/profile/cache}"
    jvm_home_opt="-Duser.home=\"$state_dir/profile\""
fi
export JAVA_TOOL_OPTIONS="$jvm_home_opt ${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }$proxy_opts -Dhttp.nonProxyHosts=localhost|127.*"
exec ./gradlew "$@"
