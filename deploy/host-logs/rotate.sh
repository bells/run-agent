#!/bin/sh
set -eu

log=$1
case "${log##*/}" in
    run-agent.log|running-mcp.log) ;;
    *) exit 2 ;;
esac

if [ -f "$log.1" ]; then
    mv -f -- "$log.1" "$log.2"
fi
mv -f -- "$log" "$log.1"
