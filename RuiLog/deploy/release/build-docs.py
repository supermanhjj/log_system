#!/usr/bin/env python3
"""生成交付文档（部署手册 + 产品功能说明书）。

为什么用脚本而不是手工写 Word：文档里的命令、端口、变量名必须与清单同源，
改一版清单就要同步文档，手工改必然漂移。这里是唯一来源。

用法：python3 RuiLog/deploy/release/build-docs.py [输出目录]
默认输出到 RuiLog/docs/
"""
from __future__ import annotations

import sys
from pathlib import Path

from docx import Document
from docx.enum.section import WD_SECTION
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_LINE_SPACING
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

VERSION = "0.2.0"
DOC_VERSION = "V1.0"
DATE = "2026-12-11"

BODY_FONT = "仿宋"
HEAD_FONT = "黑体"


def set_font(run, name: str, size: float, bold: bool = False) -> None:
    run.font.name = name
    run.font.size = Pt(size)
    run.bold = bold
    run._element.rPr.rFonts.set(qn("w:eastAsia"), name)


def init_doc() -> Document:
    doc = Document()
    sec = doc.sections[0]
    sec.page_width = Cm(21)
    sec.page_height = Cm(29.7)
    sec.left_margin = Cm(3.0)
    sec.right_margin = Cm(2.5)
    sec.top_margin = Cm(2.8)
    sec.bottom_margin = Cm(2.5)

    normal = doc.styles["Normal"]
    normal.font.name = BODY_FONT
    normal.font.size = Pt(12)
    normal.element.rPr.rFonts.set(qn("w:eastAsia"), BODY_FONT)
    pf = normal.paragraph_format
    pf.line_spacing_rule = WD_LINE_SPACING.ONE_POINT_FIVE
    pf.space_before = Pt(0)
    pf.space_after = Pt(0)
    return doc


def cover(doc: Document, title: str, subtitle: str) -> None:
    for _ in range(5):
        doc.add_paragraph()
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    set_font(p.add_run(title), HEAD_FONT, 26, True)

    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_before = Pt(12)
    set_font(p.add_run(subtitle), HEAD_FONT, 16)

    for _ in range(8):
        doc.add_paragraph()

    for line in (f"版本：{VERSION}（文档 {DOC_VERSION}）", f"日期：{DATE}", "密级：内部"):
        p = doc.add_paragraph()
        p.alignment = WD_ALIGN_PARAGRAPH.CENTER
        set_font(p.add_run(line), BODY_FONT, 12)

    doc.add_page_break()


def h1(doc: Document, text: str) -> None:
    p = doc.add_paragraph()
    p.paragraph_format.space_before = Pt(12)
    p.paragraph_format.space_after = Pt(6)
    p.paragraph_format.keep_with_next = True
    set_font(p.add_run(text), HEAD_FONT, 16, True)


def h2(doc: Document, text: str) -> None:
    p = doc.add_paragraph()
    p.paragraph_format.space_before = Pt(8)
    p.paragraph_format.space_after = Pt(4)
    p.paragraph_format.keep_with_next = True
    set_font(p.add_run(text), HEAD_FONT, 13, True)


def para(doc: Document, text: str, indent: bool = True) -> None:
    p = doc.add_paragraph()
    if indent:
        p.paragraph_format.first_line_indent = Pt(24)
    for i, seg in enumerate(text.split("**")):
        run = p.add_run(seg)
        set_font(run, BODY_FONT, 12, bold=(i % 2 == 1))


def bullet(doc: Document, text: str) -> None:
    p = doc.add_paragraph(style="List Bullet")
    p.paragraph_format.line_spacing_rule = WD_LINE_SPACING.ONE_POINT_FIVE
    for i, seg in enumerate(text.split("**")):
        set_font(p.add_run(seg), BODY_FONT, 12, bold=(i % 2 == 1))


def steps(doc: Document, items: list[str]) -> None:
    for text in items:
        p = doc.add_paragraph(style="List Number")
        p.paragraph_format.line_spacing_rule = WD_LINE_SPACING.ONE_POINT_FIVE
        for i, seg in enumerate(text.split("**")):
            set_font(p.add_run(seg), BODY_FONT, 12, bold=(i % 2 == 1))


def code(doc: Document, text: str) -> None:
    p = doc.add_paragraph()
    p.paragraph_format.left_indent = Cm(0.8)
    p.paragraph_format.space_before = Pt(4)
    p.paragraph_format.space_after = Pt(4)
    lines = text.split("\n")
    for i, line in enumerate(lines):
        run = p.add_run(line)
        run.font.name = "Consolas"
        run.font.size = Pt(9)
        run.font.color.rgb = RGBColor(0x1F, 0x1F, 0x1F)
        run._element.rPr.rFonts.set(qn("w:eastAsia"), BODY_FONT)
        if i + 1 < len(lines):
            run.add_break()


def table(doc: Document, header: list[str], rows: list[list[str]], widths: list[float] | None = None) -> None:
    t = doc.add_table(rows=1, cols=len(header))
    t.style = "Table Grid"
    t.alignment = WD_TABLE_ALIGNMENT.CENTER
    for i, name in enumerate(header):
        cell = t.rows[0].cells[i]
        cell.text = ""
        set_font(cell.paragraphs[0].add_run(name), HEAD_FONT, 10.5, True)
    for row in rows:
        cells = t.add_row().cells
        for i, val in enumerate(row):
            cells[i].text = ""
            set_font(cells[i].paragraphs[0].add_run(val), BODY_FONT, 10.5)
    if widths:
        for i, w in enumerate(widths):
            for row in t.rows:
                row.cells[i].width = Cm(w)


def note(doc: Document, text: str) -> None:
    p = doc.add_paragraph()
    p.paragraph_format.left_indent = Cm(0.8)
    p.paragraph_format.space_before = Pt(4)
    set_font(p.add_run("说明：" + text), BODY_FONT, 10.5)


# ---------------------------------------------------------------------------
# 部署手册
# ---------------------------------------------------------------------------

def build_deploy_manual(out: Path) -> None:
    doc = init_doc()
    cover(doc, "瑞行·日志", "云上部署手册（Java 版）")

    h1(doc, "一、交付物与总体形态")
    para(doc, "本交付包提供瑞行·日志 Java 版（0.2.0）的离线镜像、K8s 清单、初始化脚本与文档。"
              "三个环境共用一套清单模板与一组镜像，差异只体现在数据库、检索、消息队列的参数上：")
    table(doc,
          ["环境", "容器平台", "数据库", "检索", "消息队列", "清单文件"],
          [["华为云", "CCE", "GaussDB（PG 兼容）", "CSS Elasticsearch 8.x", "ActiveMQ（STOMP 61613）", "ruilog-huawei-nacos-startup.yaml"],
           ["阿里云", "ACK", "PolarDB（PG / MySQL）", "阿里云 ES 8.x", "RocketMQ", "ruilog-ack-nacos-startup.yaml"],
           ["本地/通用", "Docker Desktop / EDAS / ServiceStage", "PostgreSQL 16 / PolarDB", "ES 8.x", "Kafka", "ruilog-managed.template.yaml"]],
          [2.0, 4.2, 3.6, 3.4, 2.8, 4.6])

    h2(doc, "1.1 关键的三个变化（与 Python 版相比）")
    bullet(doc, "**没有 GaussDB 认证代理**：GaussDB 的私有认证码由 gsjdbc4 驱动原生完成，"
                "清单里不再有 ruilog-gaussdb-proxy，也不再有 36543 端口中转。现场此前遇到的"
                "「认证报文迭代数解析失败」「业务建连超时」类问题从根上消失。")
    bullet(doc, "**一个后端镜像跑 8 个服务**：镜像内是 /app/services/ruilog-<服务>.jar，"
                "k8s 里仍是 8 个独立 Deployment，靠环境变量 SERVICE_NAME 选择启动哪个 jar；"
                "不是每个服务一个镜像。前端仍是独立的一个 nginx 镜像。")
    bullet(doc, "**配置仍是 Nacos（云上）**：华为云/阿里云两份清单只带 Nacos 连接信息，"
                "业务键（库、ES、Redis、MQ、口令）写在 Nacos 的 ruilog-application 里，与 Python 版同一套配置；"
                "本地/EDAS 场景可用通用模板的 ConfigMap 方式，两种模式靠 CONFIG_SOURCE 切换。")

    h1(doc, "二、前置检查")
    steps(doc, [
        "确认目标命名空间存在（默认 ruilog-managed），且账号有 Deployment / Service / ConfigMap / Secret 权限。",
        "确认节点可访问数据库、Elasticsearch、Redis、消息队列四类地址（安全组 / 防火墙放行）。",
        "确认已准备镜像仓库（ACR / SWR / Harbor），或按第 4 章离线导入到节点。",
        "确认数据库账号具备建表、建索引、读写权限；首次启动会自建 29 张表。",
    ])
    note(doc, "后端单副本常驻内存约 0.6~0.9 GB，8 个服务合计约 4 GB；单服务 CPU 峰值在日志高峰期的"
              "ingest 与 search，建议单实例不低于 1 核。")

    h1(doc, "三、数据库准备")
    h2(doc, "3.1 建库建账号")
    para(doc, "以 GaussDB 为例（PolarDB 把库名与账号换成现场的即可）：")
    code(doc, "CREATE DATABASE logdb ENCODING 'UTF8';\n"
              "CREATE USER loguser WITH PASSWORD '现场口令';\n"
              "GRANT ALL PRIVILEGES ON DATABASE logdb TO loguser;")
    h2(doc, "3.2 兼容性自检")
    para(doc, "包里 init/gaussdb、init/polardb 各有一份自检 SQL，先跑一遍确认版本与扩展满足要求：")
    code(doc, "gsql -h <库地址> -p 8000 -U loguser -d logdb -f init/gaussdb/gaussdb-compat-check.sql")
    h2(doc, "3.3 表结构")
    para(doc, "两种方式任选：一是执行 init/sql 下的建表脚本；二是不执行，各服务启动时会自行建表并补齐字段。"
              "现场首次部署建议执行脚本，便于 DBA 先审一遍 DDL。")
    code(doc, "psql -h <库地址> -p 5432 -U loguser -d logdb -f init/sql/ruilog-schema-pgcompat.sql")

    h1(doc, "四、镜像分发")
    h2(doc, "4.1 离线导入")
    para(doc, "images 目录按架构分两个包：x86_64 给云上节点，aarch64 给鲲鹏 / Mac M 系列。"
              "在能执行 docker 的机器上导入后再转推到仓库：")
    code(doc, "sh scripts/05-load-images.sh x86_64\n"
              "sh scripts/05-load-images.sh aarch64 harbor.local")
    para(doc, "第二个参数是仓库前缀，脚本会把 ruilog-java/backend:0.2.0-amd64 重打成 "
              "harbor.local/ruilog-java/backend:0.2.0 并可选推送（加 PUSH=1）。")
    h2(doc, "4.2 直接推仓库")
    para(doc, "若现场已有仓库且机器能连外网构建机，可用 docker tag + docker push 推两个架构，"
              "再在控制台把多架构 manifest 合并为 0.2.0，或分别部署时显式指定 -amd64 / -arm64 标签。")
    h2(doc, "4.3 镜像清单")
    table(doc, ["镜像", "说明", "体积（amd64 / arm64）"],
          [["ruilog-java/backend:0.2.0-*", "8 个服务 jar + 两套驱动 + 网关模板", "约 400 / 375 MB"],
           ["ruilog-java/frontend:0.2.0-*", "前端静态资源（nginx）", "约 52 / 53 MB"],
           ["ruilog-fluent-bit:0.2.0-*", "采集端镜像（集群内 DaemonSet 用）", "约 125 / 134 MB"]],
          [6.4, 7.4, 5.0])

    h1(doc, "五、填写配置")
    h2(doc, "5.1 云上两份清单（Nacos 模式，推荐）")
    para(doc, "ruilog-huawei-nacos-startup.yaml 与 ruilog-ack-nacos-startup.yaml 都是「Nacos 模式」："
              "清单里只有 ConfigMap ruilog-nacos（怎么连 Nacos）与镜像地址，业务配置全在 Nacos。"
              "上线只需两步：全局替换 <IMAGE_PREFIX> 与 <TAG>；填 <NACOS_SERVER_ADDR>、<NACOS_NAMESPACE>、"
              "<NACOS_TENANT>、<NACOS_GROUP>、<NACOS_USERNAME>、<NACOS_PASSWORD>、<NACOS_AUTH_ENABLED>。")
    code(doc, "kubectl apply --dry-run=client -f ruilog-huawei-nacos-startup.yaml")
    h2(doc, "5.2 发布 Nacos 配置（关键一步）")
    para(doc, "把包里 nacos/ruilog-application-huawei.yaml（或 -aliyun）发布到 Nacos："
              "Data ID 固定 ruilog-application，Group 与命名空间与清单里的 NACOS_GROUP / NACOS_NAMESPACE 一致，格式 YAML。"
              "文件里的 <...> 必须逐个替换，尤其是 GAUSSDB_HOST（填库真实地址与 8000 端口）、"
              "ACTIVEMQ_HOST、REDIS_HOST、SEARCH_URL、JWT_SECRET。")
    code(doc, "curl -X POST 'http://<nacos>:8848/nacos/v1/cs/configs' \\\n"
              "  -d 'dataId=ruilog-application' -d 'group=<NACOS_GROUP>' -d 'tenant=<NACOS_NAMESPACE>' \\\n"
              "  -d 'type=yaml' --data-urlencode \"content@nacos/ruilog-application-huawei.yaml\"")
    para(doc, "Java 版在启动时加载 Nacos，不做运行期热更新；改完配置要滚动重启对应服务。"
              "Nacos 读不到会直接启动失败（Pod 反复重启并打印 [nacos] 读取失败原因），不会带着默认配置假启动。")
    h2(doc, "5.3 通用模板 + deploy.env（本地 / EDAS）")
    para(doc, "本地或 EDAS/ServiceStage 场景用模板渲染：")
    code(doc, "cp deploy.env.example deploy.env\n"
              "vi deploy.env          # 填镜像前缀、数据库、ES、Redis、MQ、口令\n"
              "cd scripts && sh 00-render-platform.sh ../deploy.env")
    para(doc, "脚本会把模板里的 __TOKEN__ 全部替换，替换不干净会直接失败退出，不会产出半成品清单。")
    h2(doc, "5.4 必填参数")
    table(doc, ["参数", "含义", "备注"],
          [["IMAGE_PREFIX / TAG", "镜像前缀与标签", "本机导入填 ruilog-java；推仓库填 <仓库>/ruilog-java"],
           ["CONFIG_SOURCE", "env 或 nacos", "云上清单固定 nacos；通用模板默认 env"],
           ["NACOS_SERVER_ADDR", "Nacos 地址", "可写 host:8848，自动补 http:// 与 /nacos；多地址逗号分隔"],
           ["DB_FLAVOR", "gaussdb 或 polardb", "gaussdb 走原生私有认证；polardb 走标准 PG 协议"],
           ["GAUSSDB_HOST / PORT", "数据库真实地址", "华为云一般为 8000 端口；不需要再填代理端口"],
           ["GAUSSDB_SSLMODE", "require / verify-full / disable", "require=加密不校链，现场最常用"],
           ["SEARCH_URL / USER / PASSWORD", "ES 地址与账号", "自签证书时 SEARCH_INSECURE=true"],
           ["REDIS_HOST / PORT", "云上 Redis 地址", "华为云 DCS / 阿里云 Tair，集群内不部署 Redis；只用到 INCR/EXPIRE"],
           ["MQ_TYPE 及对应三段", "消息队列", "kafka / rocketmq / activemq 三选一"],
           ["JWT_SECRET", "令牌签名口令", "所有服务必须一致；上线后不要再改"],
           ["ADMIN_PASSWORD", "首次播种的 admin 口令", "库里已有 admin 时不覆盖"]],
          [5.4, 5.0, 8.4])

    h1(doc, "六、检索初始化")
    para(doc, "先建索引模板与 ILM 策略，再启动写入，否则脏字段会先落成错误类型：")
    code(doc, "export SEARCH_URL=https://<es内网地址>:9200\n"
              "export SEARCH_USER=elastic SEARCH_PASSWORD=<口令> SEARCH_INSECURE=true\n"
              "sh scripts/02-apply-template.sh")

    h1(doc, "七、部署与验收")
    h2(doc, "7.1 部署")
    code(doc, "kubectl create ns ruilog-managed        # 已存在则跳过\n"
              "kubectl apply -f ruilog-huawei-nacos-startup.yaml\n"
              "kubectl -n ruilog-managed get pods -w")
    para(doc, "9 个 Pod 全部 Running 即部署完成。后端启动顺序无强依赖，冷却时间约 15~40 秒。")
    h2(doc, "7.2 冒烟检查")
    steps(doc, [
        "前端：浏览器打开网关地址，出现登录页。",
        "登录取令牌：POST /api/auth/login，账号 admin，口令为 ADMIN_PASSWORD。",
        "服务健康：逐个访问 /api/<服务>/health，均应返回 200 与 service 名。",
        "采集通道：POST /heartbeat 上报一台主机，返回 ok 且 degraded 为空。",
        "检索：POST /api/search/query 查 * ，能看到历史数据（新库为空属正常）。",
        "概览：GET /api/dashboards/overview，指标卡与图表有数。",
    ])
    h2(doc, "7.3 一键验收脚本")
    code(doc, "export WEB_URL=http://<网关地址>\n"
              "export COLLECTOR_KEY=<界面里创建的采集器 key>\n"
              "sh scripts/04-verify.sh")

    h1(doc, "八、采集端接入")
    steps(doc, [
        "登录后进入「采集端」页，选择主机，下载接入包（tar.gz）。",
        "包内 host 形态含 fluent-bit.conf、parsers.conf、agent.env、install.sh、README.md、provision.json。",
        "把包传到目标主机，执行 install.sh；agent.env 里已写入本次签发的凭证。",
        "回到平台查看该主机状态变为「运行中」，日志速率与覆盖主机数开始增长。",
    ])
    note(doc, "接入包里的凭证只在签发时明文返回一次，库里只存 sha256；撤销后采集端立即 401。")

    h1(doc, "九、运维要点")
    bullet(doc, "**发版**：单副本服务用 maxUnavailable=0 / maxSurge=1 滚动，先起新 Pod 再杀旧 Pod。")
    bullet(doc, "**扩缩容**：ingest、search 可水平扩；agent 的心跳计数依赖 Redis，多副本共享同一 Redis 即可。")
    bullet(doc, "**日志**：kubectl logs 看标准输出；每个请求带 traceId，检索页可直接按 traceId 追。")
    bullet(doc, "**健康**：/health 给 K8s 探针；/actuator/health 给平台自监测。")
    bullet(doc, "**回滚**：镜像标签按版本保留上一版，kubectl set image 指回旧标签即可。")

    h1(doc, "十、常见问题")
    table(doc, ["现象", "排查方向"],
          [["Pod 一直 ImagePullBackOff", "镜像前缀与 TAG 是否与仓库里一致；私有仓库是否配了 imagePullSecret；节点架构是否匹配"],
           ["启动报连接数据库失败", "DB_FLAVOR 与 GAUSSDB_/POLARDB_ 前缀是否对应；口令是否填在 Secret；安全组是否放行"],
           ["GaussDB 报认证失败", "确认用 gsjdbc4（镜像已内置，按 DB_FLAVOR=gaussdb 自动选）；端口是数据库端口不是代理端口"],
           ["ES 报证书错误", "自签证书把 SEARCH_INSECURE 置 true；有可信 CA 时留空"],
           ["页面 502", "看 web 的 initContainer 日志是否有 rendered；再看对应服务 Pod 是否 Ready"],
           ["启动报 Nacos 读取失败", "看 Pod 日志 [nacos] 行：地址/命名空间/账号/Data ID 逐项核对；NACOS_TENANT 与 NACOS_NAMESPACE 要填同一个命名空间 ID"],
           ["改了 Nacos 配置没生效", "Java 版启动时加载，需 kubectl rollout restart 对应 Deployment"],
           ["心跳 degraded 含 redis", "REDIS_HOST 填云上 Redis 内网地址；本地验证时注意集群里 host.docker.internal 可能只解析到 IPv6"],
           ["写入返回 401 采集器凭证无效", "界面签发的是 rk_ 开头台账凭证；INGEST_COLLECTOR_KEYS 是旧式整串比对，二者不要混用"],
           ["MQ 不可用时写入仍成功但 degraded=true", "这是设计行为：网关降级直写 ES，恢复后自动回到 MQ 链路"]],
          [7.0, 11.8])

    h1(doc, "十一、附：目录结构")
    code(doc, "瑞行·日志_云上部署交付包_0.2.0_V1.0/\n"
              "├── README.md                 首次上手\n"
              "├── 交付清单.md               文件级清单与校验\n"
              "├── deploy.env.example        通用模板参数\n"
              "├── init/                     建表与兼容性自检 SQL\n"
              "├── manifests/                三套清单（云上两份 Nacos 模式 + 通用模板）\n"
              "├── nacos/                    两份 Nacos 配置模板（华为云 / 阿里云）\n"
              "├── scripts/                  渲染 / 导入 / 初始化 / 验收\n"
              "├── images/                   双架构离线镜像\n"
              "├── collector/                集群内采集器清单模板\n"
              "├── host-agent/               主机采集端安装包与脚本\n"
              "└── docs/                     部署手册、功能说明书")

    out.parent.mkdir(parents=True, exist_ok=True)
    doc.save(out)


# ---------------------------------------------------------------------------
# 产品功能说明书
# ---------------------------------------------------------------------------

def build_feature_manual(out: Path) -> None:
    doc = init_doc()
    cover(doc, "瑞行·日志", "产品功能说明书（Java 版）")

    h1(doc, "一、产品定位")
    para(doc, "瑞行·日志面向企业内网的多租户日志平台：统一接收主机、容器、中间件与应用日志，"
              "提供秒级检索、聚合分析、看板、告警与智能问答，并以租户为边界做数据隔离。"
              "Java 版（0.2.0）是与 Python 版功能对齐的重构实现，接口契约、前端页面、数据表结构保持不变。")

    h1(doc, "二、总体架构")
    para(doc, "后端 8 个服务，各自独立进程、独立端口（统一 8000），对外经网关按 /api/<域>/ 路由：")
    table(doc, ["服务", "职责", "端点数", "主要页面"],
          [["auth-service", "登录、令牌签发与校验、租户上下文", "7", "登录页"],
           ["system-service", "用户/角色/菜单/字典/配置、存储与索引管理、自监测与诊断", "37", "系统管理、存储配置、自监测"],
           ["ingest-service", "日志接收（HTTP/采集器）、解析管线、富化、入库、数据源与台账", "30", "数据接入、数据源、采集端"],
           ["search-service", "检索、直方图、PPL 统计、上下文、保存视图、检索指标", "9", "日志检索"],
           ["dashboard-service", "运行总览、看板配置、8 类图表取数", "10", "总览、看板"],
           ["alarm-service", "规则模板、租户规则、事件判定、静默与维护、通知", "20", "告警规则、告警事件"],
           ["ai-service", "模型接入、PPL 语法规则、能力注册、自然语言转 PPL", "20", "智能问答、模型配置"],
           ["agent-service", "采集端注册、心跳、配置下发、升级任务、接入包与凭证", "16", "采集端管理"]],
          [4.0, 9.2, 2.0, 5.2])
    para(doc, "数据流：采集端 → 接入网关（ingest）→ 解析/富化 → 消息队列（或直写）→ Elasticsearch；"
              "检索服务查 ES，看板服务按看板配置聚合，告警服务定时评估规则并落事件表。")

    h1(doc, "三、功能域说明")
    h2(doc, "3.1 登录与权限")
    bullet(doc, "账号口令登录，签发 JWT（HS256），默认有效期 1440 分钟，可配。")
    bullet(doc, "角色：平台管理员、租户管理员、普通查看者；平台级配置仅平台管理员可改。")
    bullet(doc, "租户隔离：所有查询强制带租户条件，跨租户访问返回 403，未知租户返回 404。")
    h2(doc, "3.2 系统管理")
    bullet(doc, "用户、角色、菜单、字典的增删改查与启停；审计日志记录关键操作。")
    bullet(doc, "存储配置：索引保留期、分片与副本、别名滚动策略。")
    bullet(doc, "自监测：8 个组件健康、一键诊断、全链路拓扑与数据流动效。")
    h2(doc, "3.3 数据接入")
    bullet(doc, "接收协议：HTTP 批量 JSON、采集器通道（带凭证）、Syslog。")
    bullet(doc, "解析管线：grok / json / 多行合并，支持试解析与历史重放（dryRun）。")
    bullet(doc, "数据源管理：数据源 CRUD、启停、健康巡检与静默事件。")
    bullet(doc, "主机台账：主机归属租户，未登记主机按文件名或拒绝策略处理。")
    h2(doc, "3.4 日志检索")
    bullet(doc, "关键字 + 字段过滤 + 时间范围；PPL 语句支持 where / stats / fields / sort / head。")
    bullet(doc, "直方图与统计、上下文前后若干行、保存视图、检索 P95 指标。")
    h2(doc, "3.5 总览与看板")
    bullet(doc, "运行总览：写入量、活动告警、检索 P95、来源健康度，30 秒缓存。")
    bullet(doc, "看板：图表配置化，支持 8 类图表与明细表，单图异常时只降级该图。")
    h2(doc, "3.6 告警")
    bullet(doc, "规则模板 + 租户规则，支持阈值、静默窗口、维护期。")
    bullet(doc, "事件生命周期：触发 → 通知 → 关闭 / 维护；关联检索按真实字段生成 PQL。")
    h2(doc, "3.7 智能能力")
    bullet(doc, "模型接入按平台级维护，密钥落库只留掩码，可在线探测连通性。")
    bullet(doc, "自然语言转 PPL：真实调用模型，输出经四道校验闸门（结构、白名单、租户、写操作）后返回。")
    h2(doc, "3.8 采集端管理")
    bullet(doc, "心跳上报自动注册主机，状态按心跳间隔与阈值判定（运行中 / 告警中 / 离线 / 维护中）。")
    bullet(doc, "配置下发与指令确认；升级任务按 delivered / acked 计算进度。")
    bullet(doc, "接入包一键生成（host / container 两形态），凭证只在签发时明文返回一次。")

    h1(doc, "四、技术特性")
    table(doc, ["维度", "说明"],
          [["技术栈", "Spring Boot 3.2 + MyBatis-Plus + JDK 17；每服务一个 Maven 模块，共用一个后端镜像"],
           ["数据库", "GaussDB 用 gsjdbc4 原生驱动（私有认证码 10/11/12），PolarDB/PG 用标准驱动；按 DB_FLAVOR 切换"],
           ["配置", "云上用 Nacos 单 Data ID（common + services.<服务>），本地可用 ConfigMap；启动时加载"],
           ["检索", "手写 ES HTTP 客户端，请求体与旧版同源，PPL 与聚合 DSL 可直接对照排障"],
           ["可观测", "每请求 traceId；/health 供探针；管理端点 /actuator/health、/actuator/info"],
           ["契约", "路径、方法、请求体、返回字段与错误结构（detail）与 Python 版逐一对齐，前端零改动"],
           ["前端", "Vue 单页应用，nginx 承载；网关配置运行时渲染，DNS 与命名空间不写死"]],
          [3.4, 15.4])

    h1(doc, "五、版本说明与已知限制")
    para(doc, "本版为 0.2.0（交付版 V1.0），覆盖 Python 版全部 149 个端点。"
              "相对 Python 版的部署侧变化：去掉 GaussDB 认证代理、配置仍走 Nacos、单镜像多服务。"
              "功能侧保持对齐，未新增业务功能。")
    bullet(doc, "已知限制：集群内 Redis 若只暴露 IPv4，而集群 DNS 把 host.docker.internal 解析为 IPv6，心跳会降级；请用集群内 Service 名。")
    bullet(doc, "已知限制：MQ 不可用时网关降级直写 ES，写入结果里 degraded=true，恢复后自动回切。")
    bullet(doc, "已知限制：AI 能力依赖外部模型服务可达，内网不通时只有规则类功能可用。")

    out.parent.mkdir(parents=True, exist_ok=True)
    doc.save(out)


def main() -> int:
    outdir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2] / "docs"
    outdir.mkdir(parents=True, exist_ok=True)
    deploy = outdir / f"瑞行·日志_部署手册_Java版_{DOC_VERSION}.docx"
    feature = outdir / f"瑞行·日志_产品功能说明书_Java版_{DOC_VERSION}.docx"
    build_deploy_manual(deploy)
    build_feature_manual(feature)
    for f in (deploy, feature):
        print(f"[doc] {f} {f.stat().st_size // 1024} KB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
