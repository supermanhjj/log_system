#!/usr/bin/env python3
"""生成三套部署清单（通用模板 / 阿里云 ACK / 华为云 CCE）。

为什么用脚本生成而不是手抄三份：8 个服务 × 探针/资源/环境变量完全同构，
手抄必然漂移（旧版清单就出现过"批量替换镜像时漏掉 initContainer"的事故）。
单一来源在这里，改一处重新生成即可。

占位符两种风格，各自对应现场习惯：
  * 云上两份：`<IMAGE_PREFIX>` / `<TAG>` / `<GAUSSDB_HOST>` … 运维直接全局替换
  * 通用模板：`__IMAGE_PREFIX__` / `__TAG__` … 交给 scripts/00-render-platform.sh 用 deploy.env 渲染

用法：
  python3 RuiLog/deploy/release/render-manifests.py
"""
from __future__ import annotations

from pathlib import Path

BASE = Path(__file__).resolve().parents[2]           # RuiLog/
OUT = BASE / "deploy" / "manifests"

NAMESPACE = "ruilog-managed"
BACKEND = "ruilog-java/backend"
FRONTEND = "ruilog-java/frontend"

SERVICES = [
    ("auth-service", "鉴权与令牌签发"),
    ("system-service", "系统管理、存储与自监测"),
    ("ingest-service", "日志接收、解析与入库"),
    ("search-service", "日志检索与聚合"),
    ("dashboard-service", "总览与看板取数"),
    ("alarm-service", "告警规则与事件"),
    ("ai-service", "模型接入与 NL→PPL"),
    ("agent-service", "采集端心跳与配置下发"),
]

# 环境变量：键、默认值/占位符、注释。键名沿用 Python 版，换实现不改现场。
ENV_ITEMS = [
    ("TZ", "Asia/Shanghai", "时区"),
    ("NGINX_RESOLVER", "", "留空自动取 Pod 的 /etc/resolv.conf；集群 DNS 固定地址时才显式填"),
    ("PLATFORM_TENANT", "log-system", "平台自身租户 code"),
    ("DB_FLAVOR", "@@DB_FLAVOR@@", "gaussdb=华为云 GaussDB（直连，原生驱动走私有认证码）；polardb=阿里云 PolarDB"),
    ("DB_DIALECT", "@@DB_DIALECT@@", "gaussdb/postgres=原生 PG 语法；mysql=PolarDB MySQL，执行前改写 SQL"),
    ("GAUSSDB_HOST", "@@GAUSSDB_HOST@@", "GaussDB 真实地址（Java 版直连，不再经认证代理）"),
    ("GAUSSDB_PORT", "@@GAUSSDB_PORT@@", ""),
    ("GAUSSDB_USER", "@@GAUSSDB_USER@@", ""),
    ("GAUSSDB_DB", "@@GAUSSDB_DB@@", ""),
    ("GAUSSDB_SSLMODE", "@@GAUSSDB_SSLMODE@@", "require=加密不校链；verify-full=校链"),
    ("POLARDB_HOST", "@@POLARDB_HOST@@", "DB_DIALECT=postgres 时生效（PolarDB PG 版，5432）"),
    ("POLARDB_PORT", "@@POLARDB_PORT@@", ""),
    ("POLARDB_USER", "@@POLARDB_USER@@", ""),
    ("POLARDB_DB", "@@POLARDB_DB@@", ""),
    ("POLARDB_SSLMODE", "@@POLARDB_SSLMODE@@", ""),
    ("POLARDB_MYSQL_HOST", "@@POLARDB_MYSQL_HOST@@", "DB_DIALECT=mysql 时生效（PolarDB MySQL 版，3306）"),
    ("POLARDB_MYSQL_PORT", "@@POLARDB_MYSQL_PORT@@", ""),
    ("POLARDB_MYSQL_USER", "@@POLARDB_MYSQL_USER@@", ""),
    ("POLARDB_MYSQL_DB", "@@POLARDB_MYSQL_DB@@", ""),
    ("POLARDB_MYSQL_SSLMODE", "@@POLARDB_MYSQL_SSLMODE@@", ""),
    ("DB_POOL_MAX", "10", "每服务连接池上限"),
    ("DB_POOL_MIN", "1", ""),
    ("SEARCH_URL", "@@SEARCH_URL@@", "ES 8.x 地址，带协议与端口"),
    ("SEARCH_USER", "@@SEARCH_USER@@", ""),
    ("SEARCH_INSECURE", "@@SEARCH_INSECURE@@", "自签证书或内网 HTTP 时填 true"),
    ("SEARCH_TIMEOUT", "30", "单次请求超时（秒）"),
    ("SEARCH_READY_TIMEOUT", "60", "启动时就绪等待上限（秒）"),
    ("SEARCH_SHARDS", "@@SEARCH_SHARDS@@", "索引分片数"),
    ("SEARCH_REPLICAS", "@@SEARCH_REPLICAS@@", "索引副本数"),
    ("AGG_ENGINE", "es", "聚合引擎：es（默认）或 ch"),
    ("CLICKHOUSE_HTTP_URL", "@@CLICKHOUSE_HTTP_URL@@", "AGG_ENGINE=ch 时才需要"),
    ("CLICKHOUSE_DB", "ruilog", ""),
    ("CLICKHOUSE_USER", "@@CLICKHOUSE_USER@@", ""),
    ("REDIS_HOST", "@@REDIS_HOST@@", "缓存：心跳计数、事件判定缓存"),
    ("REDIS_PORT", "@@REDIS_PORT@@", ""),
    ("REDIS_DB", "0", ""),
    ("MQ_TYPE", "@@MQ_TYPE@@", "kafka / rocketmq / activemq，三选一"),
    ("ROCKETMQ_NAMESRV", "@@ROCKETMQ_NAMESRV@@", ""),
    ("ROCKETMQ_TOPIC", "ruilog.logs.raw", ""),
    ("ROCKETMQ_GROUP", "ruilog-ingest", ""),
    ("KAFKA_BROKER", "@@KAFKA_BROKER@@", ""),
    ("KAFKA_TOPIC_RAW", "ruilog.logs.raw", ""),
    ("KAFKA_TOPIC_DLQ", "ruilog.logs.dlq", "无法入库的消息落此主题留证（无租户/JSON 非法/mapping 冲突）"),
    ("KAFKA_SECURITY_PROTOCOL", "@@KAFKA_SECURITY_PROTOCOL@@", "PLAINTEXT / SASL_SSL"),
    ("KAFKA_SASL_MECHANISM", "@@KAFKA_SASL_MECHANISM@@", ""),
    ("KAFKA_SSL_CA_LOCATION", "@@KAFKA_SSL_CA_LOCATION@@", ""),
    ("ACTIVEMQ_HOST", "@@ACTIVEMQ_HOST@@", ""),
    ("ACTIVEMQ_PORT", "@@ACTIVEMQ_PORT@@", ""),
    ("ACTIVEMQ_QUEUE", "@@ACTIVEMQ_QUEUE@@", ""),
    ("ACTIVEMQ_DEST_TYPE", "@@ACTIVEMQ_DEST_TYPE@@", "queue / topic"),
    ("INGEST_STORAGE_MODE", "kafka", "kafka=网关写 MQ 再回写 ES；es=直写 ES；dual=两边都写"),
    ("MQ_CONSUMER_ENABLED", "1", "0=关闭内置 MQ 消费端（只写不读，排障用）"),
    ("INGEST_COLLECTOR_KEYS", "", "环境变量采集器凭证（逗号分隔，整串比对）。正式接入请用界面签发的台账凭证"),
    ("INGEST_API_KEYS", "", "环境变量接入 key（k=租户，逗号分隔），仅兼容旧采集端"),
    ("INGEST_MAX_BATCH", "500", "单批最多条数"),
    ("INGEST_MAX_PAYLOAD", "1048576", "单条最大字节"),
    ("AGENT_SERVICE_URL", "http://agent-service:8000", "ingest 反查采集端健康与台账"),
    ("SOURCE_HEALTH_INTERVAL_SEC", "300", "数据源静默巡检间隔"),
]

# 云上（华为云/阿里云）模式：配置在 Nacos，清单只带"怎么连 Nacos"与镜像信息。
# 业务键（库、ES、Redis、MQ、口令）全在 Nacos 的 ruilog-application 里，
# 与 Python 版 ruilog-huawei-nacos-startup.yaml 的部署口径一致，现场既有配置可直接复用。
NACOS_ITEMS = [
    ("CONFIG_SOURCE", "nacos", "env=只用清单里的键值；nacos=启动时从配置中心加载"),
    ("NACOS_SERVER_ADDR", "@@NACOS_SERVER_ADDR@@",
     "多个地址逗号分隔，按顺序回落；可写 host:8848，自动补 http:// 与 /nacos"),
    ("NACOS_NAMESPACE", "@@NACOS_NAMESPACE@@", "命名空间 ID"),
    ("NACOS_TENANT", "@@NACOS_TENANT@@", "v1 接口的命名空间参数名（历史叫法），与 NAMESPACE 同值"),
    ("NACOS_GROUP", "@@NACOS_GROUP@@", "配置分组"),
    ("NACOS_DATA_ID", "ruilog-application", "一个 Data ID 装全部服务配置"),
    ("NACOS_USERNAME", "@@NACOS_USERNAME@@", ""),
    ("NACOS_PASSWORD", "@@NACOS_PASSWORD@@", ""),
    ("NACOS_AUTH_ENABLED", "@@NACOS_AUTH_ENABLED@@", "开了鉴权的 Nacos 填 true"),
    ("NACOS_CONFIG_FORMAT", "yaml", ""),
    ("NACOS_TIMEOUT", "10", "拉配置超时（秒）"),
]

SECRET_ITEMS = [
    ("GAUSSDB_PASSWORD", "@@GAUSSDB_PASSWORD@@"),
    ("POLARDB_PASSWORD", "@@POLARDB_PASSWORD@@"),
    ("POLARDB_MYSQL_PASSWORD", "@@POLARDB_MYSQL_PASSWORD@@"),
    ("SEARCH_PASSWORD", "@@SEARCH_PASSWORD@@"),
    ("REDIS_PASSWORD", "@@REDIS_PASSWORD@@"),
    ("JWT_SECRET", "@@JWT_SECRET@@"),
    ("ACCESS_TOKEN_EXPIRE_MINUTES", "1440"),
    ("AUTH_SEED_ADMIN_PASSWORD", "@@ADMIN_PASSWORD@@"),
    ("CLICKHOUSE_PASSWORD", "@@CLICKHOUSE_PASSWORD@@"),
    ("ROCKETMQ_ACCESS_KEY", ""),
    ("ROCKETMQ_SECRET_KEY", ""),
    ("KAFKA_SASL_USERNAME", ""),
    ("KAFKA_SASL_PASSWORD", ""),
    ("ACTIVEMQ_USER", ""),
    ("ACTIVEMQ_PASSWORD", ""),
]


def fill(text: str, style: str) -> str:
    """把 @@TOKEN@@ 换成 <TOKEN> 或 __TOKEN__。"""
    return _angle(text) if style == "angle" else _underscore(text)


def _angle(text: str) -> str:
    out = []
    i = 0
    while True:
        a = text.find("@@", i)
        if a < 0:
            out.append(text[i:])
            break
        b = text.find("@@", a + 2)
        out.append(text[i:a] + "<" + text[a + 2:b] + ">")
        i = b + 2
    return "".join(out)


def _underscore(text: str) -> str:
    out = []
    i = 0
    while True:
        a = text.find("@@", i)
        if a < 0:
            out.append(text[i:])
            break
        b = text.find("@@", a + 2)
        out.append(text[i:a] + "__" + text[a + 2:b] + "__")
        i = b + 2
    return "".join(out)


def header(title: str, lines: list[str]) -> str:
    body = "\n".join("# " + ln if ln else "#" for ln in lines)
    return f"# {title}\n{body}\n"


def nacos_configmap() -> str:
    out = [
        "apiVersion: v1",
        "kind: ConfigMap",
        "metadata:",
        "  name: ruilog-nacos",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        "    app.kubernetes.io/part-of: ruilog",
        "data:",
    ]
    for key, val, note in NACOS_ITEMS:
        if note:
            out.append(f"  # {note}")
        out.append(f'  {key}: "{val}"')
    return "\n".join(out) + "\n"


def env_configmap() -> str:
    out = [
        "apiVersion: v1",
        "kind: ConfigMap",
        "metadata:",
        "  name: ruilog-env",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        "    app.kubernetes.io/part-of: ruilog",
        "data:",
    ]
    for key, val, note in ENV_ITEMS:
        if note:
            out.append(f"  # {note}")
        out.append(f'  {key}: "{val}"')
    return "\n".join(out) + "\n"


def secret() -> str:
    out = [
        "---",
        "apiVersion: v1",
        "kind: Secret",
        "metadata:",
        "  name: ruilog-secret",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        "    app.kubernetes.io/part-of: ruilog",
        "type: Opaque",
        "# stringData 直接写明文，apply 前替换成现场口令；也可以改成 data + base64。",
        "stringData:",
    ]
    for key, val in SECRET_ITEMS:
        out.append(f'  {key}: "{val}"')
    return "\n".join(out) + "\n"


def service(name: str) -> str:
    port = 80 if name == "web" else 8000
    return "\n".join([
        "---",
        "apiVersion: v1",
        "kind: Service",
        "metadata:",
        f"  name: {name}",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        "    app.kubernetes.io/part-of: ruilog",
        "spec:",
        "  type: ClusterIP",
        "  selector:",
        f"    app: {name}",
        "  ports:",
        f"    - name: http",
        f"      port: {port}",
        "      targetPort: " + str(port),
        "      protocol: TCP",
    ]) + "\n"


def backend_deployment(name: str, desc: str, mode: str = "env") -> str:
    if mode == "nacos":
        env_from = [
            "          envFrom:",
            "            - configMapRef:",
            "                name: ruilog-nacos",
        ]
    else:
        env_from = [
            "          envFrom:",
            "            - configMapRef:",
            "                name: ruilog-env",
            "            - secretRef:",
            "                name: ruilog-secret",
        ]
    return "\n".join([
        "---",
        "apiVersion: apps/v1",
        "kind: Deployment",
        "metadata:",
        f"  name: {name}",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        f"    app: {name}",
        "    app.kubernetes.io/part-of: ruilog",
        "  annotations:",
        f'    ruilog.io/role: "{desc}"',
        "spec:",
        "  replicas: 1",
        "  # 单副本 + 长连接：先起新 Pod 再杀旧 Pod，避免发版出现无实例窗口",
        "  strategy:",
        "    type: RollingUpdate",
        "    rollingUpdate:",
        "      maxUnavailable: 0",
        "      maxSurge: 1",
        "  selector:",
        "    matchLabels:",
        f"      app: {name}",
        "  template:",
        "    metadata:",
        "      labels:",
        f"        app: {name}",
        "    spec:",
        "      containers:",
        f"        - name: {name}",
        f"          image: '@@IMAGE_PREFIX@@/backend:@@TAG@@'",
        "          imagePullPolicy: IfNotPresent",
        "          ports:",
        "            - containerPort: 8000",
        "              name: http",
        *env_from,
        "          env:",
        "            # 同一个镜像靠这个变量选择启动哪个服务",
        "            - name: SERVICE_NAME",
        f"              value: {name}",
        "            - name: POD_NAME",
        "              valueFrom:",
        "                fieldRef:",
        "                  fieldPath: metadata.name",
        "          readinessProbe:",
        "            httpGet:",
        "              path: /health",
        "              port: 8000",
        "            initialDelaySeconds: 20",
        "            periodSeconds: 10",
        "            timeoutSeconds: 3",
        "            failureThreshold: 6",
        "          livenessProbe:",
        "            httpGet:",
        "              path: /health",
        "              port: 8000",
        "            initialDelaySeconds: 90",
        "            periodSeconds: 20",
        "            timeoutSeconds: 5",
        "            failureThreshold: 6",
        "          resources:",
        "            requests:",
        "              cpu: 100m",
        "              memory: 256Mi",
        "            limits:",
        "              cpu: 500m",
        "              memory: 1Gi",
        "          lifecycle:",
        "            preStop:",
        "              exec:",
        "                # 先摘流量再退出：graceful shutdown 会在 30s 内收尾在途请求",
        "                command: [\"/bin/sh\", \"-c\", \"sleep 5\"]",
        "      terminationGracePeriodSeconds: 40",
    ]) + "\n"


def web_deployment(mode: str = "env") -> str:
    return "\n".join([
        "---",
        "apiVersion: apps/v1",
        "kind: Deployment",
        "metadata:",
        "  name: web",
        f"  namespace: {NAMESPACE}",
        "  labels:",
        "    app: web",
        "    app.kubernetes.io/part-of: ruilog",
        "spec:",
        "  replicas: 1",
        "  strategy:",
        "    type: RollingUpdate",
        "    rollingUpdate:",
        "      maxUnavailable: 0",
        "      maxSurge: 1",
        "  selector:",
        "    matchLabels:",
        "      app: web",
        "  template:",
        "    metadata:",
        "      labels:",
        "        app: web",
        "    spec:",
        "      initContainers:",
        "        # 网关配置在启动时渲染：DNS 与命名空间来自运行期，换集群不重建镜像。",
        "        # 渲染脚本与模板都在后端镜像里（/app/config），因此这里也用后端镜像。",
        "        - name: render-nginx-conf",
        "          image: '@@IMAGE_PREFIX@@/backend:@@TAG@@'",
        "          imagePullPolicy: IfNotPresent",
        "          command: [\"/bin/sh\", \"/app/config/render-nginx.sh\"]",
        # nacos 模式下网关不读业务配置：resolver 自动取 /etc/resolv.conf，命名空间走 downward API
        *(["          envFrom:", "            - configMapRef:", "                name: ruilog-env"]
          if mode == "env" else []),
        "          env:",
        "            - name: POD_NAMESPACE",
        "              valueFrom:",
        "                fieldRef:",
        "                  fieldPath: metadata.namespace",
        "          volumeMounts:",
        "            - name: nginx-conf-dir",
        "              mountPath: /etc/nginx/conf.d",
        "          resources:",
        "            requests:",
        "              cpu: 10m",
        "              memory: 32Mi",
        "            limits:",
        "              cpu: 200m",
        "              memory: 128Mi",
        "      containers:",
        "        - name: web",
        "          image: '@@IMAGE_PREFIX@@/frontend:@@TAG@@'",
        "          imagePullPolicy: IfNotPresent",
        "          ports:",
        "            - containerPort: 80",
        "              name: http",
        "          readinessProbe:",
        "            httpGet:",
        "              path: /index.html",
        "              port: 80",
        "            initialDelaySeconds: 3",
        "            periodSeconds: 10",
        "          livenessProbe:",
        "            httpGet:",
        "              path: /index.html",
        "              port: 80",
        "            initialDelaySeconds: 30",
        "            periodSeconds: 20",
        "          resources:",
        "            requests:",
        "              cpu: 20m",
        "              memory: 32Mi",
        "            limits:",
        "              cpu: 300m",
        "              memory: 256Mi",
        "          volumeMounts:",
        "            - name: nginx-conf-dir",
        "              mountPath: /etc/nginx/conf.d",
        "      volumes:",
        "        - name: nginx-conf-dir",
        "          emptyDir: {}",
    ]) + "\n"


def body(mode: str = "env") -> str:
    parts = [nacos_configmap()] if mode == "nacos" else [env_configmap(), secret()]
    for name, _ in SERVICES:
        parts.append(service(name))
    parts.append(service("web"))
    for name, desc in SERVICES:
        parts.append(backend_deployment(name, desc, mode))
    parts.append(web_deployment(mode))
    return "\n".join(parts)


MANAGED_HEAD = header("瑞行·日志 Java 版 通用部署清单模板（本地 K8s / EDAS / ServiceStage 共用）", [
    "用法：",
    "  1) 复制 deploy.env.example 为 deploy.env，按现场填值（含数据库、ES、Redis、MQ、口令）",
    "  2) cd scripts && sh 00-render-platform.sh ../deploy.env",
    "  3) 产物 manifests/ruilog-managed.yaml 可直接 kubectl apply -f，或在云控制台导入",
    "",
    "与 Python 版清单的差异：",
    "  * 不再有 ruilog-gaussdb-proxy：GaussDB 私有认证由 gsjdbc4 驱动原生完成",
    "  * 8 个服务共用一个镜像，靠 SERVICE_NAME 选择启动项（不是每服务一镜像）",
    "  * 启动配置全部来自 ruilog-env / ruilog-secret，不再依赖 Nacos 配置中心",
    "  * web 的 nginx 配置由 initContainer 渲染，DNS/命名空间运行期注入",
])

ACK_HEAD = header("瑞行·日志 Java 版 阿里云 ACK + Nacos 启动清单", [
    "适用：ACK + Nacos 2.x + PolarDB + 阿里云 ES 8.x + RocketMQ / ActiveMQ",
    "对象：1 ConfigMap + 9 Service + 9 Deployment（8 服务 + 前端），无 PVC",
    "配置全在 Nacos：dataId=ruilog-application，group=<NACOS_GROUP>，namespace=<NACOS_NAMESPACE>",
    "清单里只有「怎么连 Nacos」和镜像地址，业务键（库/ES/Redis/MQ/口令）改 Nacos 即可",
    "",
    "上线前两步：",
    "  1) 全局替换 <IMAGE_PREFIX> 与 <TAG>（缺省 ruilog-java）",
    "  2) 填 <NACOS_*>，把 nacos/ruilog-application-aliyun.yaml 发布到对应 Data ID",
    "",
    "与 Python 版清单的差异：没有 ruilog-gaussdb-proxy，GaussDB 由 gsjdbc4 驱动直连。",
])

HUAWEI_HEAD = header("瑞行·日志 Java 版 华为云 CCE + Nacos 启动清单", [
    "适用：CCE + Nacos 2.x + GaussDB（PG 兼容）+ 华为云 CSS ES8 + ActiveMQ",
    "对象：1 ConfigMap + 9 Service + 9 Deployment（8 服务 + 前端），无 PVC",
    "配置全在 Nacos：dataId=ruilog-application，group=<NACOS_GROUP>，namespace=<NACOS_NAMESPACE>",
    "清单里只有「怎么连 Nacos」和镜像地址，业务键（库/ES/Redis/MQ/口令）改 Nacos 即可",
    "",
    "上线前两步：",
    "  1) 全局替换 <IMAGE_PREFIX> 与 <TAG>（缺省 ruilog-java）",
    "  2) 填 <NACOS_*>，把 nacos/ruilog-application-huawei.yaml 发布到对应 Data ID",
    "",
    "测试环境口径：ActiveMQ（STOMP 61613）、Redis 用云上 DCS、ES 用 CSS，均不在集群内起容器。",
    "GaussDB 直连：Java 版用 gsjdbc4 原生完成私有认证码握手，",
    "GAUSSDB_HOST/PORT 填数据库真实地址（一般 8000），不是代理的 36543。",
])


def main() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    targets = [
        ("ruilog-managed.template.yaml", MANAGED_HEAD, "under", "env"),
        ("ruilog-ack-nacos-startup.yaml", ACK_HEAD, "angle", "nacos"),
        ("ruilog-huawei-nacos-startup.yaml", HUAWEI_HEAD, "angle", "nacos"),
    ]
    for fname, head, style, mode in targets:
        text = head + fill(body(mode), style)
        (OUT / fname).write_text(text, encoding="utf-8")
        print(f"[render] {OUT / fname}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
