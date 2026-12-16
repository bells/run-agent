#!/usr/bin/env bash
set -euo pipefail

deploy_dir=$(cd "$(dirname "$0")/.." && pwd)
workspace=$(mktemp -d)
trap 'rm -rf -- "$workspace"' EXIT
export PATH="$workspace:$PATH"
export AGENT_TOKEN=public-fixture MCP_TOKEN=private-fixture
export AGENT_HEAD=1111111111111111111111111111111111111111
export MCP_HEAD=2222222222222222222222222222222222222222
agent=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
mcp=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
active=aaaaaaaaaaaa-123456789abc
export ACTIVE_STATE="$active $agent $mcp cccccccccccc-123456789abc"
cat > "$workspace/gh" <<'GH'
#!/usr/bin/env bash
set -eu
[[ $1 == api ]]
case "$2" in
  repos/bells/run-agent/*) [[ $GH_TOKEN == public-fixture ]]; head=$AGENT_HEAD ;;
  repos/bells/running-mcp-server/*) [[ $GH_TOKEN == private-fixture ]]; head=$MCP_HEAD ;;
  *) exit 2 ;;
esac
case "$2" in
  */commits/main) echo "$head" ;;
  */compare/*...main) echo "${RELATION:-ahead}" ;;
  */actions/workflows/ci.yml/runs\?*branch=main*event=push*head_sha=*)
    echo "${CONCLUSION:-success}" ;;
  *) exit 2 ;;
esac
GH
chmod +x "$workspace/gh"
plan() {
  OPERATION=$1 AGENT_SHA=$2 MCP_SHA=$3 bash "$deploy_dir/production-plan.sh"
}
reject() {
  if plan "$@" > /dev/null; then
    echo "Invalid production plan accepted" >&2
    exit 1
  fi
}
expect() {
  local output
  output=$(plan "$1" "$2" "$3")
  grep -Fxq "agent=$4" <<< "$output"
  grep -Fxq "mcp=$5" <<< "$output"
  grep -Fxq "action=$6" <<< "$output"
  grep -Fxq "active=$active" <<< "$output"
}

expect agent "$AGENT_HEAD" '' "$AGENT_HEAD" "$mcp" deploy
expect mcp '' "$MCP_HEAD" "$agent" "$MCP_HEAD" deploy
expect deploy "$AGENT_HEAD" "$MCP_HEAD" "$AGENT_HEAD" "$MCP_HEAD" deploy
expect deploy '' "$MCP_HEAD" "$agent" "$MCP_HEAD" deploy
expect deploy "$agent" '' "$agent" "$mcp" unchanged
expect rollback '' '' "$agent" "$mcp" rollback
expect check '' '' "$agent" "$mcp" check
reject agent "$agent" ''
reject mcp '' "$mcp"
reject mcp "$AGENT_HEAD" "$MCP_HEAD"
reject deploy '' ''
reject deploy 'main' ''
reject deploy '' $'bad\naction=rollback'
reject rollback "$agent" ''
reject unknown '' ''
CONCLUSION=failure reject deploy "$AGENT_HEAD" ''
CONCLUSION=null reject mcp '' "$MCP_HEAD"
RELATION=diverged reject deploy '' "$MCP_HEAD"
ACTIVE_STATE="$active $agent $mcp -" reject rollback '' ''
ACTIVE_STATE="$active $agent invalid -" reject check '' ''
echo 'Production plan tests passed'

# Exercise the Actions SSH boundary without connecting to a server.
export DEPLOY_HOST=deploy.example.invalid DEPLOY_USER=fixture DEPLOY_PORT=2222
export DEPLOY_SSH_KEY=fixture DEPLOY_KNOWN_HOSTS=fixture
cat > "$workspace/ssh" <<'SSH'
#!/usr/bin/env bash
set -eu
[[ -z ${DEPLOY_SSH_KEY:-} && -z ${DEPLOY_KNOWN_HOSTS:-} ]]
[[ -f $RUN_AGENT_SSH_CONFIG && -s $RUN_AGENT_SSH_KNOWN_HOSTS ]]
grep -Fq 'Port 2222' "$RUN_AGENT_SSH_CONFIG"
case "${!#}" in
  *' status-mcp') echo "$ACTIVE_STATE" ;;
  *' deploy-mcp aaaaaaaaaaaa-123456789abc') cat > "$BUNDLE_COPY" ;;
  *' rollback-mcp aaaaaaaaaaaa-123456789abc') echo 'internal server message' ;;
  *) exit 1 ;;
esac
SSH
chmod +x "$workspace/ssh"
export BUNDLE_COPY="$workspace/copy"
connect() { bash "$deploy_dir/production-ssh.sh" "$@"; }
[[ $(connect status-mcp) == "$ACTIVE_STATE" ]]
[[ -z $(connect rollback-mcp "$active") ]]
echo 'fixture payload' > "$workspace/input"
connect publish-mcp "$active" "$workspace/input"
cmp "$workspace/input" "$BUNDLE_COPY"
if DEPLOY_HOST=$'example.invalid\nProxyCommand false' connect status-mcp; then exit 1; fi
if connect rollback-mcp 'bad; id'; then exit 1; fi
echo 'Production SSH tests passed'
