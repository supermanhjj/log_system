#!/bin/sh
# RuiLog 主机采集器安装脚本（Fluent Bit 5.2.0，Linux amd64）
# 适用：Ubuntu 22.04/24.04、Debian 12、RHEL/CentOS 8/9
#
# 用法：
#   sudo sh install.sh \
#     --ingest-host 10.10.10.21 \
#     --ingest-port 80 \
#     --collector-key dev-collector-key \
#     --cluster-id offline-cluster \
#     --app-name order-service
#
# 说明：--ingest-host 填平台网关(SLB/ELB)内网地址；--ingest-port 填 80（网关把 /ingest/ 转发到 ingest-service）。
set -eu

INGEST_HOST=""
INGEST_PORT="80"
COLLECTOR_KEY="dev-collector-key"
CLUSTER_ID="offline-cluster"
APP_NAME="$(hostname 2>/dev/null || echo host)"
HOST_NAME="$(hostname 2>/dev/null || echo host)"

while [ $# -gt 0 ]; do
  case "$1" in
    --ingest-host) INGEST_HOST="$2"; shift 2 ;;
    --ingest-port) INGEST_PORT="$2"; shift 2 ;;
    --collector-key) COLLECTOR_KEY="$2"; shift 2 ;;
    --cluster-id) CLUSTER_ID="$2"; shift 2 ;;
    --app-name) APP_NAME="$2"; shift 2 ;;
    --host-name) HOST_NAME="$2"; shift 2 ;;
    -h|--help)
      sed -n '2,20p' "$0"
      exit 0
      ;;
    *)
      echo "未知参数：$1" >&2
      exit 2
      ;;
  esac
done

if [ "$(id -u)" -ne 0 ]; then
  echo "请用 root 或 sudo 执行" >&2
  exit 2
fi
if [ -z "$INGEST_HOST" ]; then
  echo "必须指定 --ingest-host（任一 K8s 节点内网 IP）" >&2
  exit 2
fi

DIR=$(cd "$(dirname "$0")" && pwd)
PKG_DIR="$DIR/packages"
CONF="$DIR/config/fluent-bit.conf"

if [ ! -f "$CONF" ]; then
  echo "找不到 $CONF" >&2
  exit 2
fi

# 识别系统
OS_ID="unknown"
OS_VER="unknown"
if [ -f /etc/os-release ]; then
  . /etc/os-release
  OS_ID="${ID:-unknown}"
  OS_VER="${VERSION_ID:-unknown}"
fi

echo "[info] os=$OS_ID $OS_VER arch=$(uname -m)"
if [ "$(uname -m)" != "x86_64" ]; then
  echo "[error] 安装包只提供 linux/amd64，当前是 $(uname -m)" >&2
  echo "        aarch64 主机请用容器方式：sudo sh docker-run.sh ...（镜像已在 images/aarch64）" >&2
  exit 2
fi

# 选择 Debian 包
choose_deb() {
  case "$OS_ID:$OS_VER" in
    ubuntu:22.04|ubuntu:22.*) echo "$PKG_DIR/fluent-bit_5.2.0_jammy_amd64.deb" ;;
    ubuntu:24.04|ubuntu:24.*) echo "$PKG_DIR/fluent-bit_5.2.0_noble_amd64.deb" ;;
    debian:*)                 echo "$PKG_DIR/fluent-bit_5.2.0_debian_amd64.deb" ;;
    *)                        echo "$PKG_DIR/fluent-bit_5.2.0_debian_amd64.deb" ;;
  esac
}

# 安装
if command -v dpkg >/dev/null 2>&1; then
  DEB=$(choose_deb)
  echo "[install] $DEB"
  dpkg -i "$DEB"
elif command -v rpm >/dev/null 2>&1; then
  RPM="$PKG_DIR/fluent-bit-5.2.0-x86_64.rpm"
  echo "[install] $RPM"
  rpm -Uvh --replacepkgs "$RPM"
else
  echo "[error] 既没有 dpkg 也没有 rpm，请改用 docker-run.sh" >&2
  exit 2
fi

# 配置与目录
mkdir -p /etc/fluent-bit /etc/ruilog /var/lib/ruilog/buffer
install -m 0644 "$CONF" /etc/fluent-bit/fluent-bit.conf

# RHEL 系系统日志路径是 /messages，不是 /syslog
case "$OS_ID" in
  rhel|centos|rocky|almalinux|fedora)
    sed -i.bak 's#/var/log/syslog#/var/log/messages#g' /etc/fluent-bit/fluent-bit.conf
    rm -f /etc/fluent-bit/fluent-bit.conf.bak
    ;;
esac

cat > /etc/ruilog/agent.env <<EOF
COLLECTOR_KEY=$COLLECTOR_KEY
HOST_NAME=$HOST_NAME
INGEST_HOST=$INGEST_HOST
INGEST_PORT=$INGEST_PORT
APP_NAME=$APP_NAME
CLUSTER_ID=$CLUSTER_ID
EOF
chmod 600 /etc/ruilog/agent.env

# systemd 注入环境变量（包自带的 service 不读这个文件，用 drop-in 补）
mkdir -p /etc/systemd/system/fluent-bit.service.d
cat > /etc/systemd/system/fluent-bit.service.d/ruilog.conf <<'EOF'
[Service]
EnvironmentFile=/etc/ruilog/agent.env
EOF

systemctl daemon-reload
systemctl enable fluent-bit
systemctl restart fluent-bit

sleep 2
echo "[status]"
systemctl --no-pager --full status fluent-bit | sed -n '1,12p' || true
echo "[health] http://127.0.0.1:2020/api/v1/health"
curl -s http://127.0.0.1:2020/api/v1/health || true
echo
echo "[ok] 安装完成。查看日志：journalctl -u fluent-bit -f"
echo "[next] 在 RuiLog Web → Agent 管理 确认该主机心跳；再到日志查询确认业务日志。"
