#!/usr/bin/env bash
# Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
# Licensed under the Apache License, Version 2.0.
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 || -z ${1:-} || $1 == *:* || ! -t 0 ]]; then
  printf 'Usage: bash %s EXISTING_REPORT_USERNAME [REPORT_ID] (interactive terminal; no password argument)\n' "$0" >&2
  exit 2
fi
path=/
if [[ $# == 2 ]]; then
  [[ $2 =~ ^[a-zA-Z0-9_-]+$ ]] || exit 2
  path="/reports/$2"
fi

# The index and per-report API can persist expiry when read. Only fetch the shell:
# curl does not execute its JavaScript or follow redirects.
if ! result=$(curl --disable --noproxy '*' --resolve localhost:6062:127.0.0.1 --proto '=http' \
  --connect-timeout 2 --max-time 10 --basic --user "$1" --silent --show-error --fail \
  --output /dev/null \
  --write-out '%{http_code} %{time_connect} %{time_starttransfer} %{time_total}\n%header{server-timing}' \
  "http://localhost:6062$path"); then
  printf 'No authenticated timing sample. Do not retry with guessed credentials.\n' >&2
  exit 1
fi

read -r status connect first_byte total <<< "${result%%$'\n'*}"
stages=${result#*$'\n'}
pattern='^auth;dur=([0-9]+),[[:space:]]*report;dur=([0-9]+)$'
if [[ $status != 200 || ! $stages =~ $pattern ]]; then
  printf 'No timing sample: expected HTTP 200 with auth and report Server-Timing stages (HTTP %s).\n' "$status" >&2
  exit 1
fi

printf 'Shell HTTP %s: connect=%ss first_byte=%ss total=%ss auth=%sms report=%sms\n' \
  "$status" "$connect" "$first_byte" "$total" "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}"
