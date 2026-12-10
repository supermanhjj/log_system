# 主机采集器（K8s 之外）

采物理机/虚机上已经落盘的日志：业务日志、系统日志、Nginx。采集器只做搬运，
字段解析在服务端完成。

## 文件

| 文件 | 用途 |
|---|---|
| `install.sh` | x86_64 安装脚本（deb/rpm + systemd） |
| `docker-run.sh` | 容器方式，x86_64 / aarch64 都能用 |
| `config/fluent-bit.conf` | 采集配置（不含 syslog 监听） |
| `config/fluent-bit.env.example` | 环境变量样例 |
| `packages/` | Fluent Bit 5.2.0 的 amd64 deb/rpm |

## 安装前必须确认

```sh
uname -m                                  # x86_64 用 install.sh；aarch64 用 docker-run.sh
curl -I http://<网关地址>/index.html        # 平台 Web 必须能通
```

平台网关（阿里云 SLB / 华为云 ELB）要放行 80，且 `/ingest/` 路径由网关转到
ingest-service。平台清单里的 web 网关已经内置了这条路由，不需要额外配。

## x86_64：包安装

```sh
cd host-agent
sudo sh install.sh \
  --ingest-host 10.0.0.20 \
  --ingest-port 80 \
  --collector-key "<采集器key>" \
  --cluster-id "<集群标识>" \
  --app-name order-service
```

## aarch64：容器方式

```sh
cd host-agent
sudo sh docker-run.sh \
  --ingest-host 10.0.0.20 \
  --ingest-port 80 \
  --collector-key "<采集器key>" \
  --cluster-id "<集群标识>" \
  --app-name order-service
```

容器方式使用交付包里的 `ruilog-fluent-bit:0.9.3-amd64`（x86_64）或 `ruilog-fluent-bit:0.9.3-arm64`（aarch64），不是官方 `fluent/fluent-bit` 镜像名；脚本发现本机没有镜像时会自动从包里导入，导入后还会再校验一次。已推到私网仓库时用环境变量指定：

```sh
FLUENTBIT_IMAGE=<REGISTRY>/ruilog-fluent-bit:0.9.3 sh docker-run.sh ...
```

## 参数

| 参数 | 必填 | 说明 |
|---|---|---|
| `--ingest-host` | 是 | 平台网关内网地址（SLB/ELB），不是 K8s 节点 IP |
| `--ingest-port` | 否 | 默认 80 |
| `--collector-key` | 否 | 默认 `dev-collector-key`；正式接入用 Web 创建的真实 key |
| `--cluster-id` | 否 | 写入日志 `cluster_id` |
| `--app-name` | 否 | 写入日志 `app`，建议英文短名 |
| `--host-name` | 否 | 默认本机 hostname |

## 改日志路径

默认采 `/var/log/app/*.json`、`/var/log/app/*.log`、系统日志、Nginx access/error。
日志在别处时改 `/etc/fluent-bit/fluent-bit.conf` 里对应 INPUT 的 `Path`，
一个 INPUT 只能写一个路径，多目录就复制多段 INPUT 并各自给 Tag 与 DB 文件名。

改完必须重启：

```sh
sudo systemctl restart fluent-bit
systemctl status fluent-bit --no-pager
```

## syslog 接入说明

本版**不再监听 5140/UDP**（现场安全组封端口）。需要接网络设备或旧系统日志时，
让设备直接 POST 到平台 `/ingest` 接口（见手册 8.4），不要在本机开端口。

## 排错

```sh
curl -s http://127.0.0.1:2020/api/v1/health
journalctl -u fluent-bit -n 100 --no-pager | grep -iE 'error|401|404|retry'
docker logs -f ruilog-fluent-bit         # 容器方式
```

- 401：collector key 不对；
- 404：URI/端口不对，URI 固定 `/ingest/collector`；
- 连接拒绝：网关没放行 80，或 web/ingest Pod 没起。
