#!/bin/sh
# Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0

trace=$1
: > "$trace"
engine='{"id":"engine","category":"model","name":"Model","type":"select","options":[{"value":"standard","name":"Peer Standard"},{"value":"fast","name":"Peer Fast"}]'
while IFS= read -r frame; do
    case "$frame" in
        *'"method":"initialize"'*'"protocolVersion":1'*|*'"protocolVersion":1'*'"method":"initialize"'*)
            method=initialize
            result='{"protocolVersion":1,"agentCapabilities":{}}'
            ;;
        *'"method":"session/new"'*)
            method=session/new
result='{"sessionId":"bestie-peer-session","modes":{"currentModeId":"review","availableModes":[{"id":"review","name":"Review"}]},"configOptions":['"$engine"',"currentValue":"standard"}]}'
            ;;
        *'"method":"session/prompt"'*)
            case "$frame" in *'"text":"Bestie foreground probe"'*) ;; *) exit 1 ;; esac
            case "$frame" in *'"sessionId":"bestie-peer-session"'*) ;; *) exit 1 ;; esac
            method=session/prompt
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"bestie-peer-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Scripted foreground reply"}}}}'
            result='{"stopReason":"end_turn"}'
            ;;
*'"method":"session/set_config_option"'*)
case "$frame" in *'"configId":"engine"'*) ;; *) exit 1 ;; esac
case "$frame" in *'"value":"fast"'*) ;; *) exit 1 ;; esac
case "$frame" in *'"sessionId":"bestie-peer-session"'*) ;; *) exit 1 ;; esac
method=session/set_config_option
result='{"configOptions":['"$engine"',"currentValue":"fast"}]}'
;;
        *) exit 1 ;;
    esac
    id=${frame#*'"id":'}
    id=${id%%[!0-9]*}
    [ -n "$id" ] || exit 1
    printf '%s\n' "$method" >> "$trace"
    printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$result"
done
