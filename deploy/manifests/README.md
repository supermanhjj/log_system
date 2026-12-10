# 平台清单

本目录有三套清单，按现场和配置源选择，不要混用：

| 文件 | 用途 | 配置来源 |
|---|---|---|
| `ruilog-managed.template.yaml` | 阿里云正式 EDAS / 华为云 ServiceStage | ConfigMap + Secret + 环境变量 |
| `ruilog-ack-nacos-startup.yaml` | 阿里云测试云 ACK | Nacos Data ID `ruilog-application` |
| `ruilog-huawei-nacos-startup.yaml` | 华为云测试环境 CCE | Nacos Data ID `ruilog-application`；GaussDB/ActiveMQ/ES8 配置样例 |

## EDAS / 华为

`ruilog-managed.template.yaml` 是模板，不要手工改，用渲染脚本替换占位符：

```sh
sh ../scripts/00-render-platform.sh ../deploy.env
```

产物包含 9 Deployment、9 Service、2 ConfigMap、1 Secret、0 PVC。模板默认带 `imagePullSecrets`；`deploy.env` 的 `PULL_SECRET` 为空时，渲染脚本删除该字段，适配 ACK/ACR、CCE/SWR 的预置或免密拉取。

## 阿里云测试云 ACK + Nacos

`ruilog-ack-nacos-startup.yaml` 是完整启动清单，包含 9 Deployment、9 Service、1 ConfigMap（`ruilog-nacos`）、0 Secret、0 PVC。后端容器用 `args` 指定 uvicorn 启动参数：`args` 覆盖镜像默认 CMD，ENTRYPOINT 仍会执行，先按 `SERVICE_NAME` 从 Nacos 拉配置再启动；不要改成 `command`，那会覆盖 ENTRYPOINT 导致配置不加载；web 的 nginx 模板已烘进 backend 镜像，initContainer 只从 Nacos 读 `web` 段参数并渲染。

Nacos 连接参数（`NACOS_SERVER_ADDR`、`NACOS_NAMESPACE`、`NACOS_GROUP`、`NACOS_DATA_ID`、账号密码等）集中在 ConfigMap `ruilog-nacos`，各容器用 `envFrom` 引用，只单独设置 `SERVICE_NAME`。连接信息变一次只改 ConfigMap 一处；改完必须 `kubectl -n ruilog-managed rollout restart deploy`，env 只在容器创建时注入。

使用前必须替换 `<REGISTRY>`、`<TAG>`、`<nacos-*>` 占位符。**web 与 ingest 的 initContainers 里也有 `image:` 行，批量替换 `- image:` 时容易漏掉**，漏了会报 `Init:InvalidImageName`。

Data ID 固定为 `ruilog-application`，命名空间填现场**命名空间 ID**（默认 `public`，自建命名空间则填控制台里的 ID），不要照配置文件名（如 `xxx-huawei.yaml`）创建 Data ID。阿里云 Nacos 配置使用 `../nacos/ruilog-application-aliyun.yaml`，华为云使用 `../nacos/ruilog-application-huawei.yaml`。

## 华为云测试环境 CCE + Nacos

`ruilog-huawei-nacos-startup.yaml` 与阿里云 Nacos 清单结构相同，包含 9 Deployment、9 Service、1 ConfigMap（`ruilog-nacos`）、0 Secret、0 PVC；差异只在 Nacos 配置取值：GaussDB、ActiveMQ、CSS ES8。启动 YAML 不写组件密码，只保留 Nacos 连接账号。

## 对外端口（NodePort，全部 ≥30000）

9 个 Service 均为 NodePort，对外端口取 30000 以上并避开现场禁用端口清单；容器内仍监听 8000/80（只在 Pod 网络内，不占宿主机端口）。

| 服务 | NodePort | 服务 | NodePort |
|---|---|---|---|
| web | 30080 | ingest-service | 30096 |
| agent-service | 30091 | search-service | 30097 |
| ai-service | 30092 | system-service | 30098 |
| alarm-service | 30093 | | |
| auth-service | 30094 | | |
| dashboard-service | 30095 | | |

访问入口：`http://<节点IP>:30080`。NodePort 依赖 apiserver 的 `--service-node-port-range`（默认 30000-32767），现场若改过范围需相应调整。
