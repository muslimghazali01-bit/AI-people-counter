#!/usr/bin/env bash
set -euo pipefail

echo "=== Memasang Cloudflare Tunnel (cloudflared) untuk Raspberry Pi 3 ==="
ARCH="$(dpkg --print-architecture)"
case "${ARCH}" in
    arm64)  PKG="cloudflared-linux-arm64.deb" ;;
    armhf)  PKG="cloudflared-linux-armhf.deb" ;;
    amd64)  PKG="cloudflared-linux-amd64.deb" ;;
    *)
        echo "Arkitektur tidak disokong secara automatik: ${ARCH}"
        exit 1
        ;;
esac

if ! command -v cloudflared >/dev/null 2>&1; then
    TMP_DEB="/tmp/${PKG}"
    curl -fsSL "https://github.com/cloudflare/cloudflared/releases/latest/download/${PKG}" -o "${TMP_DEB}"
    sudo dpkg -i "${TMP_DEB}"
    rm -f "${TMP_DEB}"
fi

echo ""
echo "cloudflared berjaya dipasang: $(cloudflared --version)"
echo ""
echo "Pilih cara jalankan:"
echo "  1) Ujian pantas (URL sementara percuma, tak perlu akaun Cloudflare):"
echo "     cloudflared tunnel --url http://localhost:8080"
echo ""
echo "  2) Kekal dengan domain sendiri (Zero Trust Dashboard -> Tunnels):"
echo "     sudo cloudflared service install <TOKEN_CLOUDFLARE_ANDA>"
echo ""
