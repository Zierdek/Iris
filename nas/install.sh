#!/usr/bin/env bash
# Installs the Iris receiver as a service on the NAS.
#
#   sudo bash install.sh /srv/photos           photos go to /srv/photos/Iris
#
# Run it again with the same folder to update. The token stays the same.
#
# To remove it again (your photos stay):
#   sudo systemctl disable --now iris-receiver
#   sudo rm -r /etc/systemd/system/iris-receiver.service /opt/iris /etc/iris
set -euo pipefail

[ $# = 1 ] || { echo "Say where the photos should go: sudo bash install.sh /srv/photos"; exit 1; }
SHARE="${1%/}"
HERE="$(cd "$(dirname "$0")" && pwd)"

[ "$(id -u)" = 0 ] || { echo "Run this with sudo."; exit 1; }
[ -d "$SHARE" ] || { echo "There is no folder $SHARE. Create it first, or give another one."; exit 1; }
command -v tailscale >/dev/null || { echo "Tailscale is not installed here."; exit 1; }
command -v python3 >/dev/null || { echo "Python is missing: apt install python3"; exit 1; }

# Files should belong to whoever owns the folder, so a network share treats them like the rest.
OWNER="$(stat -c %U "$SHARE")"
GROUP="$(stat -c %G "$SHARE")"
if [ "$OWNER" = root ]; then
    # The service must not run as root, so use the person who is installing it.
    OWNER="${SUDO_USER:-}"
    [ -n "$OWNER" ] && [ "$OWNER" != root ] || { echo "$SHARE belongs to root. Run this with sudo from your own account."; exit 1; }
fi

install -d -o "$OWNER" -g "$GROUP" -m 2775 "$SHARE/Iris"
install -d /opt/iris
install -m 755 "$HERE/iris_receiver.py" /opt/iris/iris_receiver.py

install -d -m 700 /etc/iris
if [ ! -s /etc/iris/token ]; then
    # 16 characters without look-alikes such as 0 and o, because you type them on a phone.
    (umask 077; python3 -c "import secrets; print(''.join(secrets.choice('abcdefghjkmnpqrstuvwxyz23456789') for _ in range(16)))" > /etc/iris/token)
fi

cat > /etc/systemd/system/iris-receiver.service <<UNIT
[Unit]
Description=Receives photos from the Iris app
After=network-online.target tailscaled.service
Wants=network-online.target
StartLimitIntervalSec=0

[Service]
User=$OWNER
Group=$GROUP
UMask=0002
LoadCredential=token:/etc/iris/token
ExecStart=/usr/bin/env python3 /opt/iris/iris_receiver.py "$SHARE/Iris"
Restart=always
RestartSec=10
# Everything it does not need is switched off. It can write to the Iris folder and nowhere else.
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths="$SHARE/Iris"
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectControlGroups=yes
RestrictSUIDSGID=yes
CapabilityBoundingSet=

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable iris-receiver
systemctl restart iris-receiver
sleep 2
if systemctl is-active --quiet iris-receiver; then
    echo
    echo "It is running as $OWNER. Enter this in Iris, under NAS upload:"
    echo "  Address:  $(tailscale ip -4 | head -1)"
    echo "  Token:    $(cat /etc/iris/token)"
else
    echo "It did not start. This says why:"
    journalctl -u iris-receiver -n 15 --no-pager
    exit 1
fi
