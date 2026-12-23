#!/usr/bin/env bash
set -euo pipefail
umask 077

fail() { printf '%s\n' "$*" >&2; exit 1; }
(( $# == 0 )) || fail "Usage: $0"

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd -- "$ROOT"

YCA=coding-agent/yca
NOTIFICATIONS=coding-agent/extensions/notifications-service
HELPER=coding-agent/extensions/sandbox-helper
BESTIE=coding-agent/extensions/bestie
BIN="$ROOT/generated/bin"
bestie_home=${BESTIE_HOME:-${YCA_BESTIE_HOME:-$HOME/.yupiik/coding-agent/bestie}}
default_config="$HOME/.yupiik/coding-agent/configuration.json"
if [[ -f $HOME/.yupiik/coding-agent/bestie-base.json ]]; then
  default_config="$HOME/.yupiik/coding-agent/bestie-base.json"
fi
config=${BESTIE_CONFIG:-${YCA_CONFIGURATION_JSON:-$default_config}}
[[ -d $bestie_home && -f $bestie_home/configuration.json && -f $config ]] ||
  fail 'Provision the Bestie home, its configuration.json overlay, and the base configuration first (BESTIE_HOME and BESTIE_CONFIG).'
bestie_home=$(realpath -e -- "$bestie_home")
config=$(realpath -e -- "$config")

# Reuse the provisioned encrypted credential for the default local installation.
vault_credential=${BESTIE_SERVICE_INSTALL_VAULT_CREDENTIAL_ENCRYPTED:-}
default_vault_credential="$HOME/.config/bestie/credentials/bestie-vault.cred"
if [[ -z $vault_credential && $bestie_home == "$HOME/.yupiik/coding-agent/bestie" &&
      ( -e $default_vault_credential || -L $default_vault_credential ) ]]; then
  vault_credential=$default_vault_credential
fi
vault_args=()
if [[ -n $vault_credential ]]; then
  [[ $vault_credential == /* && -f $vault_credential && -s $vault_credential &&
      -O $vault_credential && ! -L $vault_credential ]] || fail 'Invalid encrypted Bestie vault credential file.'
  vault_args=(--vault-credential-encrypted "$vault_credential")
fi

# Keep the reactor tests away from the real user configuration and service sockets.
scratch= tmp= staging=
cleanup() {
  for dir in "$scratch" "$tmp" "$staging"; do
    if [[ -n $dir ]]; then rm -rf -- "$dir"; fi
  done
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
scratch=$(mktemp -d "${XDG_RUNTIME_DIR:?A user runtime directory is required}/bb.XXXXXX")
tmp=$(mktemp -d "${TMPDIR:-/tmp}/bb.XXXXXX")
mkdir -m 700 -- "$scratch/home"
# Parallel reactor build, keeping one core for the OS and shell: 16 cores -> -T15, 2 -> -T1, 1 -> -T1.
cores=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || printf '1\n')
threads=$(( cores - 1 ))
if (( threads < 1 )); then
  threads=1
fi
build=(env -u SSH_AUTH_SOCK HOME="$scratch/home" TMPDIR="$tmp" XDG_CONFIG_HOME="$scratch/home/config"
  XDG_RUNTIME_DIR="$scratch" GIT_TERMINAL_PROMPT=0 mvn -B -ntp -e -Dmaven.build.cache.enabled=false
  "-Dmaven.repo.local=$HOME/.m2/repository" "-T${threads}")
"${build[@]}" "-DargLine=-Duser.home=$scratch/home -Djava.io.tmpdir=$tmp" clean install
for module in "$YCA" "$NOTIFICATIONS" "$HELPER"; do
  "${build[@]}" -pl "$module" -Pnative arthur:native-image
done
helper="$HELPER/target/sandbox-helper.graal.bin"
[[ -f $helper && -s $helper && -x $helper && ! -L $helper ]] || fail "Missing or unsafe native helper: $helper"
"$helper" --probe
helper_pin=$(sha256sum < "$helper")
"${build[@]}" -pl "$BESTIE" -Pnative "-Dbestie.nativeSandboxHelperSha256=${helper_pin%% *}" arthur:native-image

# Stage every file before stopping Bestie. Rename, rather than overwriting live executables or following old symlinks.
install -d -m 700 -- "$BIN"
[[ $(realpath -e -- "$BIN") == "$BIN" ]] || fail 'Generated bin directory must not use a symlink.'
staging=$(mktemp -d "$BIN/.rebuild.XXXXXX")
stage() {
  local mode=$1 source=$2 name=$3
  [[ -f $source && -s $source && ! -L $source ]] || fail "Missing or unsafe build artifact: $source"
  [[ $mode != 755 || -x $source ]] || fail "Build artifact is not executable: $source"
  [[ ! -d $BIN/$name && ( ! -e $BIN/$name || -f $BIN/$name || -L $BIN/$name ) ]] ||
    fail "Unsafe publication destination: $BIN/$name"
  install -m "$mode" -- "$source" "$staging/$name"
}
shopt -s nullglob
jars=("$YCA"/target/yca-bin-*-fatjar.jar)
(( ${#jars[@]} == 1 )) || fail 'Expected exactly one YCA fat JAR from the reactor build.'
stage 644 "${jars[0]}" "${jars[0]##*/}"
stage 755 "$YCA/target/yca-bin.graal.bin" yca
stage 755 "$NOTIFICATIONS/target/notifications-service.graal.bin" notifications-service
stage 755 "$helper" sandbox-helper
[[ $(sha256sum < "$staging/sandbox-helper") == "$helper_pin" ]] || fail 'Staged sandbox helper does not match the Bestie build pin.'
stage 755 "$BESTIE/target/bestie" bestie
for lib in libawt.so libawt_headless.so libawt_xawt.so libfontmanager.so libjava.so libjavajpeg.so libjvm.so liblcms.so; do
  [[ -s $BESTIE/target/$lib ]] || fail "Missing Bestie sidecar: $lib"
done
for lib in "$BESTIE"/target/lib*.so; do
  stage 644 "$lib" "${lib##*/}"
done

export YCA_BESTIE_HOME="$bestie_home" YCA_CONFIGURATION_JSON="$config"
export YCA_BESTIE_SERVICE_RUNTIMEDIRECTORY="${YCA_BESTIE_SERVICE_RUNTIMEDIRECTORY:-$XDG_RUNTIME_DIR}"
export YCA_BESTIE_SERVICE_BUSADDRESS="${YCA_BESTIE_SERVICE_BUSADDRESS:-${DBUS_SESSION_BUS_ADDRESS:-unix:path=$YCA_BESTIE_SERVICE_RUNTIMEDIRECTORY/bus}}"
control=(bestie service control --action)
read_status() {
  local executable=$1 output record file="$tmp/bestie-status"
  local machine='^bestie-service-status-v1 installed=(true|false) enabled=(enabled|disabled|unknown) active=(active|inactive|unknown) ready=(true|false) degraded=(true|false)$'
  local legacy='^Inspection\[installed=(true|false), enabled=(enabled|disabled|unknown), active=(active|inactive|unknown), coordinator=Health\[ready=(true|false), degraded=(true|false), detail=[^][[:cntrl:]]*\]\]$'
  "$executable" "${control[@]}" status --machine true >"$file" || fail 'Bestie service status command failed.'
  # Read through EOF without stripping extra newlines. A NUL delimiter is itself invalid.
  if IFS= read -r -d '' output <"$file"; then
    fail 'Bestie service status contains an invalid byte.'
  fi
  [[ $output == *$'\n' ]] || fail 'Bestie service status is empty or truncated.'
  record=${output%$'\n'}
  # Older binaries ignore the flag and emit the human record. Never retry a failed or malformed probe.
  if [[ $record =~ $machine || $record =~ $legacy ]]; then
    status_installed=${BASH_REMATCH[1]}
    status_enabled=${BASH_REMATCH[2]}
    status_active=${BASH_REMATCH[3]}
    status_ready=${BASH_REMATCH[4]}
    status_degraded=${BASH_REMATCH[5]}
  else
    fail 'Unrecognized Bestie service status.'
  fi
  case "$status_installed:$status_enabled:$status_active:$status_ready:$status_degraded" in
    false:unknown:unknown:false:true|true:enabled:active:true:false|true:disabled:active:true:false|\
    true:enabled:active:false:true|true:disabled:active:false:true|\
    true:enabled:inactive:false:true|true:disabled:inactive:false:true) ;;
    *) fail 'Cannot determine a consistent Bestie service state.' ;;
  esac
  status=$record
}

"$staging/bestie" bestie service install --home "$bestie_home" --base-configuration "$config" \
  --native-executable "$BIN/bestie" "${vault_args[@]}" >/dev/null
read_status "$staging/bestie"
drained=false
if [[ $status_active == active ]]; then
  "$staging/bestie" "${control[@]}" stop --apply true
  drained=true
fi

for file in "$staging"/*; do
  mv -Tf -- "$file" "$BIN/${file##*/}"
done
"$BIN/bestie" bestie service install --home "$bestie_home" --base-configuration "$config" \
  --native-executable "$BIN/bestie" "${vault_args[@]}" --apply true --replace-owned true
if $drained; then
  "$BIN/bestie" "${control[@]}" resume --apply true
fi
"$BIN/bestie" "${control[@]}" start --apply true
for ((attempt = 0; attempt < 30; attempt++)); do
  read_status "$BIN/bestie"
  [[ $status_installed == true && $status_active == active ]] || fail 'Bestie is not active after start.'
  if [[ $status_ready == true ]]; then
    printf '%s\n' "$status"
    systemctl --user restart yca-notifications.service
    systemctl --user is-active yca-notifications.service
    exit 0
  fi
  sleep 1
done
fail 'Bestie was started, but authenticated readiness was not confirmed.'
