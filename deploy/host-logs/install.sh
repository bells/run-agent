#!/usr/bin/env bash
set -euo pipefail

if [[ $EUID != 0 ]]; then
    printf 'Run the host log installer as root.\n' >&2
    exit 1
fi

source_dir=$(cd -- "$(dirname -- "$0")" && pwd)
config_dir=/etc/run-agent-logs
unit=/etc/systemd/system/run-agent-logs.service
rotator=/usr/local/libexec/run-agent-rotate-log
service=run-agent-logs.service
profile=/etc/apparmor.d/usr.sbin.rsyslogd

install -d -m 0755 "$config_dir" /usr/local/libexec
if [[ -f $profile && -d /sys/kernel/security/apparmor ]]; then
    install -d -m 0755 /etc/apparmor.d/rsyslog.d
    install -m 0644 "$source_dir/rsyslog.apparmor" /etc/apparmor.d/rsyslog.d/run-agent-logs
    apparmor_parser -r "$profile"
fi

candidate="$config_dir/rsyslog.conf.new"
trap 'rm -f -- "$candidate"' EXIT
install -m 0644 "$source_dir/rsyslog.conf" "$candidate"
/usr/sbin/rsyslogd -N1 -f "$candidate"
restart=false
if ! cmp -s "$candidate" "$config_dir/rsyslog.conf" || ! cmp -s "$source_dir/run-agent-logs.service" "$unit"; then
    restart=true
fi
mv -f -- "$candidate" "$config_dir/rsyslog.conf"
install -m 0644 "$source_dir/run-agent-logs.service" "$unit"
install -m 0755 "$source_dir/rotate.sh" "$rotator"

systemctl daemon-reload
if [[ $restart == true ]] && systemctl is-active --quiet "$service"; then
    systemctl restart "$service"
fi
systemctl enable --now "$service"
test -S /run/run-agent-logs/ingest.sock

install -m 0644 "$source_dir/compose.running-mcp.yaml" "$config_dir/compose.running-mcp.yaml"
install -m 0644 "$source_dir/compose.run-agent.yaml" "$config_dir/compose.run-agent.yaml"
