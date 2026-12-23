#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODEL_DIR="${APP_DIR}/models"

echo "=== 1. Kemas kini & pasang pakej asas Raspberry Pi 3 ==="
sudo apt-get update
sudo apt-get install -y python3-pip python3-venv python3-opencv curl unzip

echo "=== 2. Cipta virtual environment (guna OpenCV sistem supaya laju) ==="
python3 -m venv --system-site-packages "${APP_DIR}/venv"
source "${APP_DIR}/venv/bin/activate"
pip install --upgrade pip
pip install Flask

echo "=== 3. Pasang TFLite Runtime (INT8 AI untuk Pi 3) ==="
if ! pip install ai-edge-litert; then
    echo "ai-edge-litert tidak tersedia untuk versi Python ini, mencuba tflite-runtime..."
    pip install tflite-runtime || echo "AMARAN: TFLite gagal dipasang; sistem akan guna mod fallback MOG2."
fi

echo "=== 4. Muat turun model AI COCO SSD-MobileNet INT8 (~4MB) ==="
mkdir -p "${MODEL_DIR}"
if [ ! -f "${MODEL_DIR}/detect.tflite" ]; then
    TMP_ZIP="/tmp/coco_ssd_mobilenet.zip"
    curl -fsSL "https://storage.googleapis.com/download.tensorflow.org/models/tflite/coco_ssd_mobilenet_v1_1.0_quant_2018_06_29.zip" -o "${TMP_ZIP}"
    unzip -o "${TMP_ZIP}" -d "${MODEL_DIR}"
    rm -f "${TMP_ZIP}"
    echo "Model berjaya dimuat turun ke ${MODEL_DIR}"
else
    echo "Model detect.tflite sudah wujud."
fi

echo "=== 5. Sediakan fail konfigurasi login (.env) ==="
if [ ! -f "${APP_DIR}/.env" ]; then
    SECRET_KEY="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
    cat > "${APP_DIR}/.env" <<EOF
PEOPLE_USER=admin
PEOPLE_PASS=TukarPasswordIni123!
PEOPLE_SECRET_KEY=${SECRET_KEY}
PEOPLE_CAMERA_INDEX=0
PEOPLE_PORT=8080
EOF
    echo "Fail .env dicipta. SILA TUKAR PEOPLE_PASS di ${APP_DIR}/.env sebelum guna Cloudflare Tunnel!"
fi

echo "=== 6. Pasang systemd service (auto-start bila Pi dihidupkan) ==="
SERVICE_FILE="/etc/systemd/system/people-counter.service"
CURRENT_USER="$(whoami)"
sudo tee "${SERVICE_FILE}" > /dev/null <<EOF
[Unit]
Description=Smart People Counter AI (Raspberry Pi 3)
After=network-online.target

[Service]
Type=simple
User=${CURRENT_USER}
WorkingDirectory=${APP_DIR}
EnvironmentFile=${APP_DIR}/.env
ExecStart=${APP_DIR}/venv/bin/python ${APP_DIR}/app.py
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl enable people-counter.service
sudo systemctl restart people-counter.service

echo ""
echo "=== SIAP! ==="
echo "Dashboard berjalan di: http://$(hostname -I | awk '{print $1}'):8080"
echo "Semak log: sudo journalctl -u people-counter -f"
