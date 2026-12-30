#!/bin/sh
# Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
trace=$1
requests=$2
: > "$trace"
: > "$requests"
model='{"id":"engine","category":"model","name":"Model","type":"select","options":[{"value":"nova","name":"Peer Nova"},{"value":"atlas","name":"Peer Atlas"}]'
variant='{"id":"effort","category":"thought_level","name":"Peer effort","type":"select","options":[{"value":"quick","name":"Quick"},{"value":"deep","name":"Deliberate"}]'
while IFS= read -r frame; do
    id=${frame#*'"id":'}
    id=${id%%[!0-9]*}
    [ -n "$id" ] || exit 1
    case "$frame" in
        *'"method":"initialize"'*)
            result='{"protocolVersion":1,"agentCapabilities":{"quota":{},"sessionCapabilities":{"options":{}}}}'
            ;;
        *'"method":"quota/status"'*)
            result='{"pools":[{"poolId":"fixture","label":"Fixture account quota","meters":[{"meterId":"primary","label":"Weekly allowance","usedPercent":37,"window":"P7D"}]}]}'
            ;;
        *'"method":"session/options"'*)
            printf '%s\n' session/options >> "$requests"
            result='{"configOptions":['"$model"',"currentValue":"atlas"},'"$variant"',"currentValue":"quick"}]}'
            ;;
        *'"method":"session/new"'*)
            printf '%s\n' session/new >> "$requests"
            case "$frame" in
                *'"configOptions":[{"configId":"engine","value":"nova"}]'*|*'"configOptions":[{"value":"nova","configId":"engine"}]'*) ;;
                *) exit 1 ;;
            esac
      result='{"sessionId":"controls-session","modes":{"currentModeId":"review","availableModes":[{"id":"review","name":"Review Only"},{"id":"apply","name":"Apply Edits"}]},"configOptions":['"$model"',"currentValue":"nova"},'"$variant"',"currentValue":"quick"}]}'
            ;;
        *'"method":"session/prompt"'*)
            printf '%s\n' session/prompt >> "$requests"
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"controls-session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Controls fixture response"}}}}'
            result='{"stopReason":"end_turn"}'
            ;;
        *'"method":"session/set_mode"'*)
            # JSON-RPC envelope members can appear in either order.
            case "$frame" in
                *'"modeId":"apply"'*)
                    printf '%s\n' apply >> "$trace"
                    result='{}'
          printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"controls-session","update":{"sessionUpdate":"config_option_update","configOptions":[%s,"currentValue":"atlas"},%s,"currentValue":"quick"}]}}}\n' "$model" "$variant"
                    ;;
                *'"modeId":"review"'*)
                    printf '%s\n' review >> "$trace"
                    printf '{"jsonrpc":"2.0","id":%s,"error":{"code":1001,"message":"private control error"}}\n' "$id"
                    continue
                    ;;
                *) exit 1 ;;
            esac
            ;;
        *'"method":"session/set_config_option"'*)
      case "$frame" in
        *'"configId":"effort"'*'"value":"deep"'*|*'"value":"deep"'*'"configId":"effort"'*)
          printf '%s\n' deep >> "$trace"
          result='{"configOptions":['"$model"',"currentValue":"nova"},'"$variant"',"currentValue":"deep"}]}'
          printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$result"
          continue
          ;;
      esac
            case "$frame" in *'"configId":"engine"'*) ;; *) exit 1 ;; esac
            case "$frame" in *'"value":"nova"'*) ;; *) exit 1 ;; esac
            printf '%s\n' nova >> "$trace"
      result='{"configOptions":['"$model"',"currentValue":"nova"},'"$variant"',"currentValue":"quick"}]}'
            ;;
        *) exit 1 ;;
    esac
    printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$result"
done
