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
tmp=$(mktemp -d /tmp/bb.XXXXXX)
mkdir -m 700 -- "$scratch/home"
build=(env -u SSH_AUTH_SOCK HOME="$scratch/home" TMPDIR="$tmp" XDG_CONFIG_HOME="$scratch/home/config"
  XDG_RUNTIME_DIR="$scratch" GIT_TERMINAL_PROMPT=0 mvn -B -ntp -Dmaven.build.cache.enabled=false
  "-Dmaven.repo.local=$HOME/.m2/repository")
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
"$staging/bestie" bestie service install --home "$bestie_home" --base-configuration "$config" \
  --native-executable "$BIN/bestie" "${vault_args[@]}" >/dev/null
status=$("$staging/bestie" "${control[@]}" status)
drained=false
case "$status" in
  'Inspection[installed=true, enabled='*', active=active, coordinator=Health['*)
    "$staging/bestie" "${control[@]}" stop --apply true
    drained=true
    ;;
  'Inspection[installed=false, '*|'Inspection[installed=true, enabled='*', active=inactive, coordinator=Health['*) ;;
  *) fail "Cannot determine whether the owned Bestie service is running: $status" ;;
esac

for file in "$staging"/*; do
  mv -Tf -- "$file" "$BIN/${file##*/}"
done
"$BIN/bestie" bestie service install --home "$bestie_home" --base-configuration "$config" \
  --native-executable "$BIN/bestie" "${vault_args[@]}" --apply true --replace-owned true
if $drained; then
  "$BIN/bestie" "${control[@]}" resume --apply true
fi
"$BIN/bestie" "${control[@]}" start --apply true
systemctl --user restart yca-notifications.service
for ((attempt = 0; attempt < 30; attempt++)); do
  status=$("$BIN/bestie" "${control[@]}" status)
  if [[ $status == 'Inspection[installed=true, enabled='*', active=active, coordinator=Health[ready=true,'* ]]; then
    printf '%s\n' "$status"
    systemctl --user is-active yca-notifications.service
    exit 0
  fi
  sleep 1
done
fail "Bestie was started, but authenticated readiness was not confirmed: $status"
