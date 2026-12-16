#!/bin/sh
# The generated body is shell input, not an execve target subject to ETXTBSY.
exec /bin/sh "$0.body" "$@"
