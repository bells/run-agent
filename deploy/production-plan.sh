#!/usr/bin/env bash
set -euo pipefail

fail() { echo "$*" >&2; exit 1; }
sha='^[a-f0-9]{40}$'
release='[a-f0-9]{12}-[a-f0-9]{12}'
[[ $ACTIVE_STATE != *$'\n'* ]] || fail "Unexpected status output."
read -r active agent mcp previous extra <<< "$ACTIVE_STATE"
[[ $active =~ ^${release}$ && $agent =~ $sha && $mcp =~ $sha && $active == "${agent:0:12}-"* &&
   ( $previous == - || $previous =~ ^${release}$ ) && -z $extra ]] || fail "Invalid active release."

verify() {
  local repo=$1 revision=$2 token=$3 relation result
  [[ $revision =~ $sha && -n $token ]] || fail "Full commit SHA and repository access required."
  export GH_TOKEN="$token"
  if [[ $OPERATION == deploy ]]; then
    relation=$(gh api "repos/bells/$repo/compare/$revision...main" --jq .status)
    [[ $relation == identical || $relation == ahead ]] || fail "Commit outside main history."
  else
    local head
    head=$(gh api "repos/bells/$repo/commits/main" --jq .sha)
    [[ $head == "$revision" ]] || fail "Superseded main push."
  fi
  result=$(gh api "repos/bells/$repo/actions/workflows/ci.yml/runs?branch=main&event=push&head_sha=$revision&per_page=1" \
    --jq '.workflow_runs[0].conclusion')
  [[ $result == success ]] || fail "No successful main push CI for $repo."
}

action=$OPERATION
case $OPERATION in
  agent) [[ -n $AGENT_SHA && -z $MCP_SHA ]] || fail "Expected RunAgent push." ;;
  mcp) [[ -z $AGENT_SHA && -n $MCP_SHA ]] || fail "Expected MCP push." ;;
  deploy) [[ -n $AGENT_SHA || -n $MCP_SHA ]] || fail "Specify at least one commit." ;;
  rollback|check)
    [[ -z $AGENT_SHA && -z $MCP_SHA ]] || fail "Unexpected version input."
    [[ $OPERATION != rollback || $previous != - ]] || fail "No rollback target." ;;
  *) fail "Unknown operation." ;;
esac

if [[ -n $AGENT_SHA || -n $MCP_SHA ]]; then
  if [[ -n $AGENT_SHA ]]; then verify run-agent "$AGENT_SHA" "$AGENT_TOKEN"; fi
  if [[ -n $MCP_SHA ]]; then verify running-mcp-server "$MCP_SHA" "$MCP_TOKEN"; fi
  action=unchanged
  if [[ $agent != "${AGENT_SHA:-$agent}" || $mcp != "${MCP_SHA:-$mcp}" ]]; then action=deploy; fi
fi
printf 'action=%s\nactive=%s\nagent=%s\nmcp=%s\nprevious=%s\n' \
  "$action" "$active" "${AGENT_SHA:-$agent}" "${MCP_SHA:-$mcp}" "$previous"
