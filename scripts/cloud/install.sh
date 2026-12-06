#!/usr/bin/env bash
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_dir=$(cd -- "$script_dir/../.." && pwd)
state_dir=$(realpath -m -- "${APPMARKET_CLOUD_STATE_DIR:-$repo_dir/.gradle/appmarket-cloud}")

if [[ "$(dpkg --print-architecture)" != amd64 ]] || ! grep -qx 'VERSION_CODENAME=trixie' /etc/os-release; then
    printf 'This installer requires Debian 13 (trixie) on amd64.\n' >&2
    exit 1
fi

sdk="$state_dir/android-sdk"
jdk="$state_dir/jdk/usr/lib/jvm/java-21-openjdk-amd64"
mkdir -p "$state_dir"
# Serialize refreshes against the same installation.
exec 9>"$state_dir/install.lock"
flock 9

install_desktop_tools() (
    packages=()
    if [[ ! -x "$jdk/bin/javac" || ! -f "$jdk/lib/libawt_xawt.so" ]]; then
        packages+=(openjdk-21-jdk-headless openjdk-21-jre-headless openjdk-21-jre)
    fi
    if [[ ! -x "$state_dir/xvfb/usr/bin/Xvfb" ]]; then
        packages+=(xvfb)
    fi
    if (( ${#packages[@]} == 0 )); then
        exit 0
    fi

    apt_dir=$(mktemp -d)
    trap 'rm -rf -- "$apt_dir"' EXIT
    mkdir -p "$apt_dir/lists/partial" "$apt_dir/archives/partial"
    cat > "$apt_dir/sources.list" <<'SOURCES'
deb [signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] https://deb.debian.org/debian trixie main
deb [signed-by=/usr/share/keyrings/debian-archive-keyring.gpg] https://security.debian.org/debian-security trixie-security main
SOURCES
    apt_opts=(-o "Dir::Etc::sourcelist=$apt_dir/sources.list" -o Dir::Etc::sourceparts=- -o "Dir::State::lists=$apt_dir/lists" -o "Dir::Cache::archives=$apt_dir/archives")
    cd "$apt_dir"
    apt-get "${apt_opts[@]}" update
    apt-get "${apt_opts[@]}" download "${packages[@]}"
    for archive in ./*.deb; do
        case "$archive" in
            ./xvfb_*) dpkg-deb -x "$archive" "$state_dir/xvfb" ;;
            ./openjdk-21-*) dpkg-deb -x "$archive" "$state_dir/jdk" ;;
        esac
    done
)

install_android_sdk() (
    missing_packages=()
    for package in 'platforms;android-37.0' 'platforms;android-37.2' 'build-tools;36.0.0' 'platform-tools'; do
        if [[ ! -s "$sdk/${package/;/\/}/package.xml" ]]; then
            missing_packages+=("$package")
        fi
    done
    if (( ${#missing_packages[@]} == 0 )); then
        exit 0
    fi

    android_tmp=$(mktemp -d)
    trap 'rm -rf -- "$android_tmp"' EXIT
    curl --retry 3 -fsSL https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip -o "$android_tmp/tools.zip"
    printf '%s  %s\n' 004febf4fc1c08a429c3a8bb9811ce5b48c69652 "$android_tmp/tools.zip" | sha1sum --check
    unzip -q "$android_tmp/tools.zip" -d "$android_tmp"
    export ANDROID_USER_HOME="$android_tmp/user" XDG_DATA_HOME="$android_tmp/user"
    mkdir -p "$ANDROID_USER_HOME" "$sdk"
    for package in "${missing_packages[@]}"; do
        (yes 2>/dev/null || :) | "$android_tmp/cmdline-tools/bin/android" --no-metrics --sdk="$sdk" sdk install "$package"
    done
)

install_desktop_tools &
desktop_pid=$!
install_android_sdk &
android_pid=$!
desktop_status=0
android_status=0
wait "$desktop_pid" || desktop_status=$?
wait "$android_pid" || android_status=$?
if (( desktop_status || android_status )); then
    printf 'Tool installation failed (desktop=%s, Android=%s).\n' "$desktop_status" "$android_status" >&2
    exit 1
fi

mkdir -p "$state_dir/android-user"

"$jdk/bin/javac" -version
"$script_dir/gradle.sh" --version
