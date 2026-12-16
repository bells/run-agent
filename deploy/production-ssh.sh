#!/usr/bin/env bash
set -euo pipefail
umask 077

operation=${1:?Missing SSH operation}
shift
case "$operation" in
  status-mcp|publish-mcp|rollback-mcp) ;;
  *) exit 2 ;;
esac
port=${DEPLOY_PORT:-22}
if [[ ! ${DEPLOY_USER:-} =~ ^[a-zA-Z_][a-zA-Z0-9_-]*$ ||
      ! ${DEPLOY_HOST:-} =~ ^[a-zA-Z0-9][a-zA-Z0-9.-]*$ ||
      ! $port =~ ^[1-9][0-9]{0,4}$ || $port -gt 65535 ||
      -z ${DEPLOY_SSH_KEY:-} || -z ${DEPLOY_KNOWN_HOSTS:-} ]]; then
  echo "Invalid production SSH settings." >&2
  exit 2
fi

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export RUN_AGENT_SSH_CONFIG="$work/config"
export RUN_AGENT_SSH_KNOWN_HOSTS="$work/known_hosts"
printf '%s\n' "$DEPLOY_SSH_KEY" > "$work/key"
printf '%s\n' "$DEPLOY_KNOWN_HOSTS" > "$RUN_AGENT_SSH_KNOWN_HOSTS"
cat > "$RUN_AGENT_SSH_CONFIG" <<CONFIG
Host production
  HostName $DEPLOY_HOST
  User $DEPLOY_USER
  Port $port
  IdentitiesOnly yes
  IdentityFile "$work/key"
  GlobalKnownHostsFile /dev/null
CONFIG
unset DEPLOY_SSH_KEY DEPLOY_KNOWN_HOSTS
# The Actions log is public. Keep daemon diagnostics and server paths off it.
if ! "$(dirname "$0")/deploy.sh" "$operation" production "$@" > "$work/output" 2> "$work/errors"; then
  echo "Production $operation failed. Check SSH access and server release state." >&2
  exit 1
fi
if [[ $operation == status-mcp ]]; then cat "$work/output"; fi
