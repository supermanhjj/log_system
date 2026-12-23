#!/usr/bin/env python3
"""生成 Java 版交付文档（5 份，与 Python 版交付文档一一对应）。

  docs/瑞行·日志_华为云CCE_Nacos部署手册_V1.0.docx
  docs/瑞行·日志_阿里云ACK_Nacos部署手册_V1.0.docx
  docs/瑞行·日志_阿里云EDAS部署手册_V1.0.docx
  docs/瑞行·日志_华为云ServiceStage部署手册_V1.0.docx
  docs/瑞行·日志_产品功能说明书_V1.0.docx

为什么用脚本生成：文档里的命令、端口、变量名必须与清单同源，改一版清单就要同步
文档，手工改必然漂移。这里是唯一来源。

用法：python3 RuiLog/deploy/release/build-docs.py [输出目录]
默认输出到 RuiLog/docs/
"""
from __future__ import annotations

import sys
from pathlib import Path

from docx import Document
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH, WD_LINE_SPACING
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

VERSION = "0.2.3"
DOC_VERSION = "V1.0"
DATE = "2026-12-14"

BODY_FONT = "仿宋"
HEAD_FONT = "黑体"


# ---------------------------------------------------------------------------
# 排版基础
# ---------------------------------------------------------------------------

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


def h3(doc: Document, text: str) -> None:
    p = doc.add_paragraph()
    p.paragraph_format.space_before = Pt(6)
    p.paragraph_format.space_after = Pt(3)
    p.paragraph_format.keep_with_next = True
    set_font(p.add_run(text), HEAD_FONT, 12, True)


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


def table(doc: Document, header: list[str], rows: list[list[str]],
          widths: list[float] | None = None) -> None:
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
            set_font(cells[i].paragraphs[0].add_run(str(val)), BODY_FONT, 10.5)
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
# 四套云上形态的参数（差异集中在这里，正文共用一套模板）
# ---------------------------------------------------------------------------

PROFILES = {
    "huawei-cce": {
        "doc": "华为云CCE_Nacos部署手册",
        "platform": "华为云 CCE",
        "console": "CCE 控制台",
        "mode": "nacos",
        "manifest": "ruilog-huawei-nacos-startup.yaml",
        "nacos_file": "ruilog-application-huawei.yaml",
        "db": "GaussDB（PostgreSQL 兼容模式）",
        "db_code": "GaussDB",
        "db_port": "8000",
        "db_flavor": "gaussdb",
        "db_dialect": "gaussdb",
        "db_desc": "华为云 GaussDB 选 PostgreSQL 兼容模式实例，记录内网地址、端口（默认 8000）、库名与账号。",
        "redis": "DCS Redis 5.0",
        "es": "CSS 云搜索服务 Elasticsearch 8.x",
        "mq": "ActiveMQ（STOMP 61613）",
        "mq_type": "activemq",
        "mq_alt": "现场已有 Kafka 时改 MQ_TYPE=kafka",
        "registry": "SWR 容器镜像服务",
        "nacos": "Nacos 2.x（华为云 CSE Nacos 或自建）",
        "gateway": "ELB / Nginx Ingress（可选）",
    },
    "aliyun-ack": {
        "doc": "阿里云ACK_Nacos部署手册",
        "platform": "阿里云 ACK",
        "console": "ACK 控制台",
        "mode": "nacos",
        "manifest": "ruilog-ack-nacos-startup.yaml",
        "nacos_file": "ruilog-application-aliyun.yaml",
        "db": "PolarDB MySQL 版（5.7 / 8.0）",
        "db_code": "PolarDBMySQL",
        "db_port": "3306",
        "db_flavor": "polardb",
        "db_dialect": "mysql",
        "db_desc": "阿里云 PolarDB 选 MySQL 8.0 版（5.7 亦可）。Java 版同一镜像按 DB_DIALECT=mysql 走 MySQL 方言，"
                    "建库用 utf8mb4，首次启动自动建 29 张表；如现场给的是 PolarDB PG 版，把 DB_DIALECT 改 postgres、端口改 5432 即可。",
        "redis": "云数据库 Redis / Tair 5.0",
        "es": "阿里云 Elasticsearch 8.x",
        "mq": "云消息队列 RocketMQ 版",
        "mq_type": "rocketmq",
        "mq_alt": "现场已有 Kafka 时改 MQ_TYPE=kafka",
        "registry": "ACR 容器镜像服务",
        "nacos": "MSE Nacos 2.x",
        "gateway": "ALB / Nginx Ingress（可选）",
    },
    "aliyun-edas": {
        "doc": "阿里云EDAS部署手册",
        "platform": "阿里云 EDAS",
        "console": "EDAS 控制台",
        "mode": "render",
        "manifest": "ruilog-managed.template.yaml",
        "nacos_file": "",
        "db": "PolarDB MySQL 版（5.7 / 8.0）",
        "db_code": "PolarDBMySQL",
        "db_port": "3306",
        "db_flavor": "polardb",
        "db_dialect": "mysql",
        "db_desc": "阿里云 PolarDB 选 MySQL 8.0 版（5.7 亦可）；DB_DIALECT=mysql 时服务自动走 MySQL 方言并自建表。",
        "redis": "云数据库 Redis / Tair 5.0",
        "es": "阿里云 Elasticsearch 8.x",
        "mq": "云消息队列 RocketMQ 版",
        "mq_type": "rocketmq",
        "mq_alt": "现场已有 Kafka 时改 MQ_TYPE=kafka",
        "registry": "ACR 容器镜像服务",
        "nacos": "",
        "gateway": "ALB / SLB（可选）",
    },
    "huawei-servicestage": {
        "doc": "华为云ServiceStage部署手册",
        "platform": "华为云 ServiceStage",
        "console": "ServiceStage 控制台",
        "mode": "render",
        "manifest": "ruilog-managed.template.yaml",
        "nacos_file": "",
        "db": "GaussDB（PostgreSQL 兼容模式）",
        "db_code": "GaussDB",
        "db_port": "8000",
        "db_flavor": "gaussdb",
        "db_dialect": "gaussdb",
        "db_desc": "华为云 GaussDB 选 PostgreSQL 兼容模式实例，端口默认 8000。",
        "redis": "DCS Redis 5.0",
        "es": "CSS 云搜索服务 Elasticsearch 8.x",
        "mq": "DMS Kafka / MQS 或 ActiveMQ",
        "mq_type": "kafka",
        "mq_alt": "现场只开 61613 时改 MQ_TYPE=activemq",
        "registry": "SWR 容器镜像服务",
        "nacos": "",
        "gateway": "ELB（可选）",
    },
}

SERVICES = [
    ("auth-service", "登录、令牌签发与校验、租户上下文"),
    ("system-service", "用户/角色/菜单/字典、存储与索引管理、自监测与诊断"),
    ("ingest-service", "日志接收、解析管线、富化、入库、数据源与主机台账"),
    ("search-service", "检索、直方图、PPL 统计、上下文、保存视图"),
    ("dashboard-service", "运行总览、看板配置、图表取数"),
    ("alarm-service", "规则模板、租户规则、事件判定、静默与通知"),
    ("ai-service", "模型接入、PPL 语法、能力注册、自然语言转 PPL"),
    ("agent-service", "采集端注册、心跳、配置下发、升级任务、接入包"),
]


# ---------------------------------------------------------------------------
# 部署手册（四套形态共用）
# ---------------------------------------------------------------------------

def deploy_doc(p: dict, out: Path) -> None:
    doc = init_doc()
    cover(doc, "瑞行·日志", p["doc"])

    h1(doc, "1 文档说明")
    h2(doc, "1.1 目的与读者")
    para(doc, "本文给现场实施人员使用：从零开始，把瑞行·日志 Java 版部署到 "
              + p["platform"] + " 上，并完成登录、写入、检索、告警的端到端验证。"
              "按章节顺序执行即可，命令可直接复制，需要替换的地方用尖括号标出。")
    para(doc, "读者需要具备：kubectl 基本操作、能登录云控制台、拿到数据库与中间件的账号口令。")

    h2(doc, "1.2 部署完成后的形态")
    bullet(doc, "命名空间 ruilog-managed 下有 9 个工作负载：8 个后端服务（各自独立 Deployment）+ 1 个前端 web。")
    bullet(doc, "后端只有一个镜像 ruilog-backend，靠环境变量 SERVICE_NAME 决定启动哪个服务的 jar。")
    bullet(doc, "前端是独立镜像 ruilog-web，nginx 承载静态资源并反向代理 /api/<域>/ 到对应服务。")
    bullet(doc, "数据库、Elasticsearch、Redis、消息队列全部是云上组件，集群内不起这些中间件容器。")

    h2(doc, "1.3 本版（0.2.1-V1.0）相对 Python 版的变化")
    bullet(doc, "**去掉 GaussDB 认证代理**：Java 用 gsjdbc4 驱动直连，驱动原生完成 GaussDB 私有认证码握手，"
                "不再有 ruilog-gaussdb-proxy 与 36543 中转端口，现场此前遇到的认证迭代数解析失败、建连超时问题不再出现。")
    bullet(doc, "**一个后端镜像跑 8 个服务**：镜像内是 /app/services/ruilog-<服务>.jar，K8s 里仍是 8 个 Deployment。")
    bullet(doc, "**配置方式保持两条路**：云上清单走 Nacos（CONFIG_SOURCE=nacos，业务键在配置中心）；"
                "PaaS 场景可用通用模板的 ConfigMap（CONFIG_SOURCE 缺省即 env）。两条路读同一批键名。")
    bullet(doc, "**接口契约不变**：149 个端点、前端页面、数据表结构与 Python 版一致，前端无需改动。")
    bullet(doc, "**数据库双方言**：业务 SQL 只写一套（PostgreSQL 语法），运行时按 DB_DIALECT 改写为 MySQL 方言；"
                "同一镜像既可连 GaussDB / PolarDB PG，也可连 PolarDB MySQL 5.7 / 8.0，不需要两套镜像或两份代码。")

    h2(doc, "1.4 边界与约束")
    bullet(doc, "数据库支持两类协议：PostgreSQL（GaussDB PG 兼容模式 / PolarDB PG 版 / 原生 PG）与 MySQL"
                "（PolarDB MySQL 5.7 / 8.0、MySQL 5.7 / 8.0），由 DB_DIALECT 切换。")
    bullet(doc, "配置在启动时加载，Nacos 改了配置要滚动重启对应服务，不做运行期热更新。")
    bullet(doc, "Nacos 模式读不到配置会直接启动失败并打印 [nacos] 原因，不会带着默认值假启动。")
    bullet(doc, "Redis 只用于计数与短期状态（INCR / EXPIRE / 心跳），不做持久化存储。")
    bullet(doc, "消息队列不可用时网关降级直写 Elasticsearch，返回值里 degraded=true，恢复后自动回切。")

    h1(doc, "2 交付包与部署前准备")
    h2(doc, "2.1 包结构")
    code(doc, "瑞行·日志_云上部署交付包_0.2.1_V1.0/\n"
              "├── README.md                     五分钟上手\n"
              "├── 交付清单.md                   文件级清单与校验\n"
              "├── deploy.env.example            通用模板参数（PaaS / 本地用）\n"
              "├── manifests/                    三套清单（两份 Nacos 模式 + 一份通用模板）\n"
              "├── nacos/                        两份 Nacos 配置模板（华为云 / 阿里云）\n"
              "├── images/                       双架构离线镜像（x86_64 / aarch64）\n"
              "├── init/                         建库建表与兼容性自检 SQL\n"
              "├── scripts/                      渲染、导入、初始化、验收脚本\n"
              "├── collector/                    集群内采集器清单与配置\n"
              "├── host-agent/                   主机采集端安装包与脚本\n"
              "└── docs/                         4 份部署手册 + 1 份功能说明书")

    h2(doc, "2.2 版本与镜像")
    table(doc, ["镜像", "用途", "本版标签", "架构"],
          [["ruilog-backend", "8 个后端服务（同一镜像，SERVICE_NAME 选择）",
            f"{VERSION}-amd64 / {VERSION}-arm64", "x86_64 / aarch64"],
           ["ruilog-web", "前端页面 + nginx 网关",
            f"{VERSION}-amd64 / {VERSION}-arm64", "x86_64 / aarch64"],
           ["ruilog-fluent-bit", "集群内采集器 DaemonSet",
            f"{VERSION}-amd64 / {VERSION}-arm64", "x86_64 / aarch64"]],
          [4.6, 7.0, 4.6, 3.0])
    note(doc, "后端镜像外挂三个 JDBC 驱动（PostgreSQL / gsjdbc4 / MySQL），启动时按 DB_DIALECT 只加载对应一个，"
              "不需要两套镜像。")

    h2(doc, "2.3 部署前必须确认的参数")
    table(doc, ["参数", "含义", "取值示例"],
          [["命名空间", "所有对象落地位置", "ruilog-managed"],
           ["数据库地址/端口/库名/账号", "业务库", f"<{p['db_code'].lower()}-host> / {p['db_port']} / ruilog"],
           ["Elasticsearch 地址", "检索与聚合", "https://<es-host>:9200"],
           ["Redis 地址", "计数与心跳", "<redis-host>:6379"],
           ["消息队列地址", "写入缓冲", "见 3.5 节"],
           ["镜像仓库", "拉镜像用", "<仓库>"],
           ["JWT_SECRET", "令牌签名口令，8 个服务必须一致", "32 位以上随机串"],
           ["admin 初始口令", "首次启动播种的账号口令", "现场口令策略要求的值"]],
          [5.4, 7.4, 6.4])

    h2(doc, "2.4 网络与端口")
    table(doc, ["方向", "源", "目的", "端口", "用途"],
          [["出", "集群节点", "数据库", p["db_port"], "业务读写"],
           ["出", "集群节点", "Elasticsearch", "9200", "检索与写入"],
           ["出", "集群节点", "Redis", "6379", "计数与心跳"],
           ["出", "集群节点", "消息队列", "61613 / 9876 / 9092", "写入缓冲"],
           ["入", "用户浏览器", "web Service", "80", "页面与 /api 代理"],
           ["入", "被采集主机", "web Service", "80", "采集端心跳与 /ingest/ 上报"]],
          [2.0, 3.4, 5.6, 4.2, 6.4])
    note(doc, "采集端接入走的是网关（web）的 80 端口，不是各后端服务的 8000；网关里有 /heartbeat 与 /ingest/ 两条直通规则。")

    h1(doc, "3 云资源创建")
    h2(doc, "3.1 集群与命名空间")
    steps(doc, [
        "在 " + p["console"] + " 创建 Kubernetes 集群（版本 1.24 及以上），节点规格建议 4 核 8 GB 起，至少 2 个节点。",
        "创建命名空间 ruilog-managed。",
        "确认 kubectl 已连接到该集群：kubectl get ns ruilog-managed。",
    ])

    h2(doc, f"3.2 数据库（{p['db']}）")
    para(doc, p["db_desc"])
    if p.get("db_dialect") == "mysql":
        para(doc, "创建库与账号（MySQL 协议，必须 utf8mb4，否则中文与告警规则里的 JSON 会截断）：")
        code(doc, "CREATE DATABASE ruilog DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;\n"
                  "CREATE USER 'ruilog'@'%' IDENTIFIED BY '<库口令>';\n"
                  "GRANT ALL PRIVILEGES ON ruilog.* TO 'ruilog'@'%';\n"
                  "FLUSH PRIVILEGES;")
        para(doc, "表结构两种方式任选：一是不执行任何 SQL，各服务首次启动会自建表（MySQL 建表脚本内置在镜像里，"
                  "用 GET_LOCK 串行化，多副本同时启动也只会建一次）；二是先执行 init/sql 下的脚本，便于 DBA 提前审 DDL。")
        code(doc, "mysql -h <库地址> -P " + p["db_port"] + " -u ruilog -p ruilog < init/sql/ruilog-schema-mysql.sql")
        note(doc, "PolarDB MySQL 若开了 SSL，把 POLARDB_MYSQL_SSLMODE 设成 require；内网明文就设 disable。")
    else:
        para(doc, "创建库与账号（PostgreSQL 协议；GaussDB 用 gsql，PolarDB 用 psql）：")
        code(doc, "CREATE DATABASE ruilog ENCODING 'UTF8';\n"
                  "CREATE USER ruilog WITH PASSWORD '<库口令>';\n"
                  "GRANT ALL PRIVILEGES ON DATABASE ruilog TO ruilog;")
        para(doc, "表结构两种方式任选：一是不执行任何 SQL，各服务首次启动会自建表并补齐字段（本版建表逻辑内置）；"
                  "二是先执行 init/sql 下的建表脚本，便于 DBA 提前审 DDL。两条路结果一致，重复执行不会报错。")
        code(doc, "psql -h <库地址> -p " + p["db_port"] + " -U ruilog -d ruilog -f init/sql/ruilog-schema-pgcompat.sql")

    h2(doc, f"3.3 缓存（{p['redis']}）")
    para(doc, "买一个 1 GB 起的实例，记录内网地址、端口、密码。平台只用到 INCR / EXPIRE / GET / DEL 四类命令，"
              "不需要开持久化，也不需要集群模式；主从版即可。")
    note(doc, "Redis 只存心跳计数与短期状态，丢了不影响业务数据；但心跳会短暂显示离线，重连后自动恢复。")

    h2(doc, f"3.4 检索（{p['es']}）")
    para(doc, "建议 3 节点、每节点 4 核 16 GB、SSD 500 GB 起；单租户日增 50 GB 以内按此规格可撑半年。"
              "创建后记录访问地址、账号口令，自签证书场景把 SEARCH_INSECURE 置 true。")
    para(doc, "版本兼容：8.x（含 8.5）与 7.10.2 语义一致；7.16 / 7.17 自带一条 x-pack 管理的 logs 模板"
              "（pattern logs-*-*），会把 logs-<租户>-<日期> 建成 data stream。平台已识别这种情况，"
              "自动改为以 data stream 名为写入目标（不建写别名），无需人工干预；如现场希望用普通索引，"
              "删掉该内置模板后再灌数据即可。")
    para(doc, "索引由平台按租户自动创建（logs-<租户>），字段映射在首次写入时确定，所以**先建模板再灌数据**：")
    code(doc, "export SEARCH_URL=https://<es-host>:9200\n"
              "export SEARCH_USER=elastic SEARCH_PASSWORD='<es口令>' SEARCH_INSECURE=true\n"
              "sh scripts/02-apply-template.sh")

    h2(doc, f"3.5 消息队列（{p['mq']}）")
    para(doc, "本形态默认用 " + p["mq"] + "；" + p["mq_alt"] + "。三个后端都支持，切换只改配置里的 MQ_TYPE 与对应三段参数。")
    table(doc, ["MQ_TYPE", "必填键", "说明"],
          [["activemq", "ACTIVEMQ_HOST / PORT(61613) / USER / PASSWORD / QUEUE / DEST_TYPE",
            "STOMP 1.2；写入等 broker 持久化回执才算成功"],
           ["rocketmq", "ROCKETMQ_NAMESRV / TOPIC / GROUP", "阿里云 RocketMQ 填接入点与实例 Topic"],
           ["kafka", "KAFKA_BROKER / TOPIC_RAW / SECURITY_PROTOCOL / SASL_*", "开了 SASL 就补齐用户名口令与协议"]],
          [3.0, 9.4, 7.6])
    note(doc, "队列语义是「写成功才 ack」：消费端把一批写进 ES 之后才确认，进程挂了不丢数据，代价是可能重复，检索侧按 event_id 去重。")

    h2(doc, f"3.6 镜像仓库（{p['registry']}）")
    para(doc, "创建镜像仓库命名空间（例如 ruilog），用于存放 ruilog-backend 与 ruilog-web 两个镜像。"
              "私有仓库需要给命名空间配置拉取凭证（第 5.6 节）。")

    if p["mode"] == "nacos":
        h2(doc, "3.7 Nacos 2.x")
        para(doc, p["nacos"] + "。要求：")
        bullet(doc, "版本 2.x（1.x 的 v1 接口也能用，但 2.x 更稳）。")
        bullet(doc, "开启鉴权时准备好用户名口令，清单里 NACOS_AUTH_ENABLED=true。")
        bullet(doc, "建一个命名空间（例如 ruilog），记下命名空间 ID——它是 UUID，不是显示名。")
        bullet(doc, "集群节点能访问 Nacos 的 8848 端口。")
        note(doc, "NACOS_NAMESPACE 与 NACOS_TENANT 必须填同一个命名空间 ID：前者是配置中心的概念，后者是 v1 接口的参数名，历史遗留两套叫法。")
        h2(doc, "3.8 网关（可选）")
        para(doc, "如果要用 " + p["gateway"] + " 暴露服务，后端指向 web Service 的 80 端口即可；"
                  "健康检查路径用 /health（固定返回 200，不会落到前端单页回退）。")
    else:
        h2(doc, "3.7 网关与配置方式")
        para(doc, "PaaS 形态不依赖 Nacos：配置放在清单里的 ConfigMap 与 Secret，由 deploy.env 渲染。"
                  "网关用 " + p["gateway"] + " 指向 web Service 的 80 端口。")

    h1(doc, "4 镜像准备与导入")
    h2(doc, "4.1 选择架构")
    table(doc, ["节点架构", "用哪个包", "典型场景"],
          [["x86_64 / amd64", "images/x86_64/ruilog-images-x86_64.tar.gz", "通用云主机"],
           ["aarch64 / arm64", "images/aarch64/ruilog-images-aarch64.tar.gz", "鲲鹏、倚天 710"]],
          [4.6, 9.0, 6.0])
    para(doc, "查看节点架构：kubectl get nodes -o wide，看 ARCHITECTURE 列（amd64 / arm64）。")

    h2(doc, "4.2 推送到云仓库")
    para(doc, "在能执行 docker 的跳板机上：")
    code(doc, "docker load -i ruilog-images-x86_64.tar.gz\n"
              "docker tag ruilog-backend:" + VERSION + "-amd64 <仓库>/ruilog-backend:" + VERSION + "\n"
              "docker tag ruilog-web:" + VERSION + "-amd64 <仓库>/ruilog-web:" + VERSION + "\n"
              "docker push <仓库>/ruilog-backend:" + VERSION + "\n"
              "docker push <仓库>/ruilog-web:" + VERSION)
    para(doc, "清单里 IMAGE_PREFIX 填 <仓库>，TAG 填 " + VERSION + "；镜像名为 ruilog-backend / ruilog-web。")

    h2(doc, "4.3 离线导入（只有私网仓库时）")
    para(doc, "包里 scripts/05-load-images.sh 做了「导入 → 重打标签 → 可选推送」三件事：")
    code(doc, "sh scripts/05-load-images.sh x86_64 <仓库>\n"
              "PUSH=1 sh scripts/05-load-images.sh x86_64 <仓库>   # 顺带推送")

    h1(doc, "5 平台部署")
    h2(doc, "5.1 部署顺序与检查点")
    steps(doc, [
        "建命名空间与拉取凭证（没有私有仓库可跳过凭证）。",
        "上传配置（Nacos 模式发 Nacos；PaaS 模式渲染清单）。",
        "填清单里的镜像与连接信息占位。",
        "kubectl apply，等 9 个 Pod 全部 Running。",
        "验证 /health、登录、写入、检索四条链路。",
    ])

    if p["mode"] == "nacos":
        h2(doc, "5.2 上传 Nacos 配置（关键一步）")
        para(doc, "包里 nacos/" + p["nacos_file"] + " 就是要发布的配置。Data ID 固定 ruilog-application，"
                  "Group 与命名空间与清单里的 NACOS_GROUP / NACOS_NAMESPACE 保持一致，格式选 YAML。"
                  "文件里所有尖括号占位必须逐个替换，重点是数据库、Redis、ES、消息队列四段与 JWT_SECRET、admin 口令。")
        code(doc, "curl -X POST 'http://<nacos>:8848/nacos/v1/cs/configs' \\\n"
                  "  -d 'dataId=ruilog-application' \\\n"
                  "  -d 'group=<NACOS_GROUP>' \\\n"
                  "  -d 'tenant=<NACOS_NAMESPACE>' \\\n"
                  "  -d 'type=yaml' \\\n"
                  "  --data-urlencode \"content@nacos/" + p["nacos_file"] + "\"")
        para(doc, "也可以用控制台「配置管理 → 配置列表 → 新建」，把文件内容整段粘进去。"
                  "发布后在 Nacos 里点「历史版本」确认内容完整，避免粘贴截断。")
        note(doc, "Java 版在启动时读取 Nacos，不做热更新：改完配置要 kubectl rollout restart 对应 Deployment。"
                  "读不到会直接启动失败，Pod 日志里有 [nacos] 开头的失败原因。")

        h2(doc, "5.3 填写启动 YAML")
        para(doc, "打开 manifests/" + p["manifest"] + "，全局替换以下占位：")
        table(doc, ["占位", "填什么"],
              [["<IMAGE_PREFIX>", "<仓库>"],
               ["<TAG>", VERSION],
               ["<NACOS_SERVER_ADDR>", "Nacos 地址，可写 host:8848，自动补 http:// 与 /nacos"],
               ["<NACOS_NAMESPACE>", "命名空间 ID（UUID）"],
               ["<NACOS_TENANT>", "与上一行同一个值"],
               ["<NACOS_GROUP>", "配置分组，默认 DEFAULT_GROUP"],
               ["<NACOS_USERNAME> / <NACOS_PASSWORD>", "开了鉴权才填，否则留空并置 NACOS_AUTH_ENABLED=false"],
               ["<NACOS_AUTH_ENABLED>", "true / false"]],
              [7.4, 11.4])
        code(doc, "kubectl apply --dry-run=client -f " + p["manifest"] + "   # 先干跑一遍")

        h2(doc, "5.4 控制台导入")
        para(doc, "两种方式任选：命令行 kubectl apply -f " + p["manifest"] + "；"
                  "或在 " + p["console"] + " 用「导入 YAML / 从文件创建」，一次贴入整份清单。")
    else:
        h2(doc, "5.2 渲染清单")
        para(doc, "PaaS 形态用通用模板渲染：模板里的双下划线占位由脚本按 deploy.env 替换，替换不干净会直接失败退出。")
        code(doc, "cp deploy.env.example deploy.env\n"
                  "vi deploy.env        # 填镜像前缀、数据库、ES、Redis、MQ、口令\n"
                  "cd scripts && sh 00-render-platform.sh ../deploy.env\n"
                  "ls ../manifests/ruilog-managed.yaml")

        h2(doc, "5.3 填写 deploy.env")
        table(doc, ["参数", "含义", "本形态取值"],
              [["IMAGE_PREFIX / TAG", "镜像前缀与标签", "<仓库> / " + VERSION],
               ["CONFIG_SOURCE", "配置来源", "env（PaaS 不依赖 Nacos）"],
               ["DB_FLAVOR", "数据库类型", p["db_flavor"]],
               ["DB_HOST / PORT / USER / PASSWORD / DB", "数据库连接", "见 3.2"],
               ["SEARCH_URL / USER / PASSWORD", "Elasticsearch", "自签证书再加 SEARCH_INSECURE=true"],
               ["REDIS_HOST / PORT / PASSWORD", "Redis", "见 3.3"],
               ["MQ_TYPE 及对应段", "消息队列", p["mq_type"]],
               ["JWT_SECRET", "令牌签名口令", "8 个服务一致"],
               ["ADMIN_PASSWORD", "admin 初始口令", "库里已有 admin 时不覆盖"]],
              [6.4, 6.4, 6.6])

        h2(doc, "5.4 导入清单")
        para(doc, "渲染产物 manifests/ruilog-managed.yaml 含 ConfigMap + Secret + 9 Service + 9 Deployment，"
                  "在 " + p["console"] + " 用「导入 K8s 资源 / 上传 YAML」一次导入，或直接 kubectl apply -f。")

    h2(doc, "5.5 初始化数据库与索引")
    para(doc, "数据库表结构由服务启动时自建，无需手工执行；索引模板建议在灌数据前执行一次：")
    code(doc, "sh scripts/02-apply-template.sh")
    para(doc, "如果现场 DBA 要求先审 DDL，执行 init/sql/ruilog-schema-pgcompat.sql，再启动服务（服务会跳过已存在的表）。")

    h2(doc, "5.6 拉取凭证（平台预置时跳过）")
    code(doc, "kubectl -n ruilog-managed create secret docker-registry ruilog-registry \\\n"
              "  --docker-server=<仓库域名> --docker-username=<账号> --docker-password=<口令>\n"
              "kubectl -n ruilog-managed patch serviceaccount default \\\n"
              "  -p '{\"imagePullSecrets\":[{\"name\":\"ruilog-registry\"}]}'")

    h2(doc, "5.7 各服务部署参数")
    h3(doc, "5.7.1 公共服务参数")
    para(doc, "9 个工作负载共用：单副本、requests 500m/1Gi、探针 /health（initialDelay 60s、period 20s、failureThreshold 5）、"
              "滚动策略 maxUnavailable=0 / maxSurge=1（先起新 Pod 再停旧 Pod，单副本也不中断）、"
              "preStop sleep 15 秒让在途请求处理完。")
    h3(doc, "5.7.2 九个工作负载的部署字段")
    table(doc, ["工作负载", "SERVICE_NAME", "容器端口", "职责"],
          [[n, n, "8000", d] for n, d in SERVICES] + [["web", "—（nginx）", "80", "静态资源 + /api 反向代理"]],
          [3.6, 4.4, 2.4, 9.0])
    h3(doc, "5.7.3 各服务专属配置键")
    para(doc, "当前 8 个服务共用一份 common，需要单服务覆盖时在该服务段下加同名键（会覆盖 common）。"
              "常见覆盖场景：search-service 单独调大 SEARCH_TIMEOUT、ingest-service 单独调 INGEST_MAX_BATCH。")
    h3(doc, "5.7.4 启动 YAML 中每个服务的关键字段")
    table(doc, ["字段", "值", "作用"],
          [["env[].name=SERVICE_NAME", "见 5.7.2", "同一镜像内选择启动哪个 jar"],
           ["env[].name=TZ", "Asia/Shanghai", "日志时间与页面时间一致"],
           ["envFrom", "ruilog-nacos（Nacos 模式）/ 模板 ConfigMap", "注入配置"],
           ["ports[].containerPort", "8000 / web 80", "集群内访问端口"],
           ["readinessProbe / livenessProbe", "GET /health", "就绪与存活判定"],
           ["readinessProbe.initialDelaySeconds", "60", "首次启动要建表、连 Nacos，给足时间"]],
          [7.0, 5.6, 7.0])
    h3(doc, "5.7.5 启动入口与初始化容器")
    bullet(doc, "后端镜像入口是 /app/docker-entrypoint.sh：按 SERVICE_NAME 找 /app/services/ruilog-<服务>.jar 并 exec java，找不到直接退出（不会静默起错服务）。")
    bullet(doc, "web 有一个 initContainer render-nginx-conf：把 nginx 模板里的集群 DNS 与命名空间占位换成运行期真实值，"
                "再 nginx -t 校验，失败就不起主容器，避免起来一个 502 的网关。")
    bullet(doc, "web 在 Nacos 模式下不挂业务配置（它只需要 NGINX_RESOLVER，留空即自动取 /etc/resolv.conf）。")

    h2(doc, "5.8 验证 Pod 与服务")
    code(doc, "kubectl -n ruilog-managed get pods -w\n"
              "kubectl -n ruilog-managed get svc\n"
              "kubectl -n ruilog-managed logs deploy/ingest-service --tail=50 | grep -i error")
    para(doc, "9 个 Pod 全部 1/1 Running 即部署完成。首次启动含建表与配置加载，约 40~90 秒。")

    h2(doc, "5.9 登录与租户初始化")
    steps(doc, [
        "浏览器打开网关地址，出现登录页。",
        "账号 admin，口令为配置里 AUTH_SEED_ADMIN_PASSWORD 的值（库里已有 admin 时不会被覆盖）。",
        "进入「租户管理」确认至少有 log-system（平台租户）与现场业务租户。",
        "进入「用户角色」给现场账号分配角色，普通账号不要给平台管理员。",
    ])
    code(doc, "curl -s -X POST http://<网关>/api/auth/login \\\n"
              "  -H 'Content-Type: application/json' \\\n"
              "  -d '{\"account\":\"admin\",\"password\":\"<口令>\"}'")

    h1(doc, "6 采集端接入")
    h2(doc, "6.1 容器采集器")
    steps(doc, [
        "登录平台，进入「采集端 → 容器采集」，下载或直接使用 collector/ 下的清单模板。",
        "填采集器凭证与日志路径（collector.env.example 里有每个变量的说明）。",
        "sh collector/render.sh 渲染出 ruilog-collector.yaml，kubectl apply -f 部署为 DaemonSet。",
        "回到平台看该集群的采集器状态变为运行中。",
    ])
    h2(doc, "6.2 主机采集器")
    steps(doc, [
        "进入「采集端 → 主机采集」，选择目标主机，下载接入包（tar.gz）。",
        "把包传到目标主机，解压后执行 sh install.sh；凭证已写进 agent.env。",
        "平台侧该主机状态从未接入变为运行中，日志速率开始增长。",
    ])
    note(doc, "接入包里的凭证只在签发时明文返回一次，库里只存 sha256；撤销后采集端立即 401。")
    h2(doc, "6.3 直推接入")
    para(doc, "没有采集器的主机可以直接 POST 到网关：")
    code(doc, "curl -X POST http://<网关>/ingest/collector \\\n"
              "  -H 'Content-Type: application/json' \\\n"
              "  -H 'X-Collector-Key: <凭证>' \\\n"
              "  -d '[{\"message\":\"hello\",\"level\":\"INFO\",\"host\":\"主机名\",\"timestamp\":\"2026-12-11T10:00:00Z\"}]'")
    note(doc, "host 必须是台账里已登记的主机，否则按 rejectReasons 返回拒绝原因；批量上限由 INGEST_MAX_PAYLOAD 控制。")

    h1(doc, "7 链路验证与自监测")
    h2(doc, "7.1 验证 MQ 写入")
    code(doc, "curl -s -X POST http://<网关>/ingest/collector \\\n"
              "  -H 'X-Collector-Key: <凭证>' -H 'Content-Type: application/json' \\\n"
              "  -d '[{\"message\":\"部署验证\",\"host\":\"<台账主机>\"}]'")
    para(doc, "返回里 accepted=1、written 对应项为 1 表示写进队列；degraded=true 说明 MQ 不可用已降级直写 ES。")
    h2(doc, "7.2 验证消费回写与检索")
    code(doc, "curl -s -X POST http://<网关>/api/search/query \\\n"
              "  -H \"Authorization: Bearer <token>\" -H 'Content-Type: application/json' \\\n"
              "  -d '{\"keyword\":\"部署验证\",\"page\":1,\"pageSize\":5}'")
    para(doc, "能查到刚写入的记录即链路闭环（采集 → 队列 → 消费 → ES → 检索）。")
    h2(doc, "7.3 自监测页面")
    bullet(doc, "「自监测总览」看 8 个组件健康、一键诊断、全链路拓扑。")
    bullet(doc, "拓扑里 MQ 节点应显示可达；若显示不可达先核对配置里的地址与端口。")
    bullet(doc, "「存储配置」页可看索引规模与保留期策略是否生效。")
    h2(doc, "7.4 消息队列认证验证")
    para(doc, "开了认证的 broker，用错口令的表现是写入直接失败（属于硬错误，不会静默降级）。"
              "核对顺序：地址 → 端口（ActiveMQ 是 61613，不是 8161 控制台端口）→ 用户名口令 → Topic/Queue 名。")
    h2(doc, "7.5 验收脚本")
    code(doc, "export WEB_URL=http://<网关>\n"
              "export ADMIN_PASSWORD=<口令>\n"
              "export COLLECTOR_KEY=<界面里创建的采集器 key>\n"
              "sh scripts/04-verify.sh")

    h1(doc, "8 日常运维")
    h2(doc, "8.1 容量与保留期")
    bullet(doc, "单后端副本常驻内存 0.6~0.9 GB，8 个服务合计约 5 GB；ingest 与 search 是 CPU 峰值。")
    bullet(doc, "索引按租户一个 logs-<租户>，日增 50 GB 以内建议保留 30 天，超过就按 7/15 天分级。")
    bullet(doc, "search-service 保持单副本：日志导出任务队列在进程内，结果文件保存在本机导出目录（默认 /var/lib/ruilog-exports），需挂载持久卷；不要通过增加副本提升导出吞吐。")
    h2(doc, "8.2 MQ 积压与消费")
    bullet(doc, "积压看 broker 侧队列深度；消费端单副本顺序消费，扩容 ingest 会按队列分区提升吞吐。")
    bullet(doc, "消费失败不会丢消息：写 ES 失败就不 ack，重连后重投，检索侧按 event_id 去重。")
    h2(doc, "8.3 Redis 与心跳")
    bullet(doc, "心跳计数在 Redis，多副本共享同一个实例即可；Redis 不可用时心跳降级但日志写入不受影响。")
    h2(doc, "8.4 ES 集群 yellow")
    bullet(doc, "单节点集群副本数必须为 0（SEARCH_REPLICAS=0），否则永远 yellow；3 节点以上设 1。")
    h2(doc, "8.5 升级与回滚")
    code(doc, "kubectl -n ruilog-managed set image deploy/auth-service auth-service=<仓库>/ruilog-backend:<新TAG>\n"
              "kubectl -n ruilog-managed rollout status deploy/auth-service\n"
              "kubectl -n ruilog-managed rollout undo deploy/auth-service   # 回滚")

    h1(doc, "9 故障排查")
    table(doc, ["现象", "排查方向"],
          [["Pod ImagePullBackOff", "镜像前缀/TAG 与仓库是否一致；私有仓库是否配 imagePullSecret；节点架构是否匹配"],
           ["Pod 启动即退出，日志有 [nacos]", "Nacos 地址、命名空间 ID、Group、Data ID、账号口令逐项核对；Data ID 是 ruilog-application，不带 .yaml"],
           ["登录报 500 / JDBC 连接失败", "DB_FLAVOR 与 GAUSSDB_/POLARDB_ 前缀是否对应；口令是否填对；安全组是否放行"],
           ["登录报 The server does not support SSL", "数据库没开 SSL 但 SSLMODE 是 require；把对应前缀的 SSLMODE 改成 disable"],
           ["页面 502", "先看 web 的 initContainer 日志有没有渲染成功；再看对应后端 Pod 是否 Ready"],
           ["拓扑里 MQ 不可达", "地址/端口/账号；ActiveMQ 用 61613；确认 Pod 网络能到 broker"],
           ["写入返回 401 采集器凭证无效", "用界面签发的采集器凭证；INGEST_COLLECTOR_KEYS 是旧式整串比对，两者不要混用"],
           ["写入成功但检索查不到", "看消费端日志有没有消费失败；ES 地址是否指向同一集群；租户是否选对"],
           ["心跳显示离线", "采集端到网关 80 端口是否通；/heartbeat 是否被网关转发"],
           ["改了 Nacos 配置没生效", "启动时加载，需 kubectl rollout restart 对应 Deployment"]],
          [7.2, 11.6])

    h1(doc, "附录 A 环境变量清单")
    table(doc, ["分组", "键", "说明"],
          [["配置来源", "CONFIG_SOURCE", "env（读环境变量）/ nacos（启动时拉配置中心）"],
           ["配置来源", "NACOS_SERVER_ADDR / NAMESPACE / TENANT / GROUP / DATA_ID / USERNAME / PASSWORD / AUTH_ENABLED", "Nacos 连接与鉴权"],
           ["平台", "PLATFORM_TENANT", "平台租户编码，默认 log-system"],
           ["数据库", "DB_FLAVOR", "gaussdb / polardb"],
           ["数据库", "DB_DIALECT", "gaussdb / postgres / mysql，决定 SQL 是否改写成 MySQL 方言"],
           ["数据库", "GAUSSDB_HOST / PORT / USER / DB / PASSWORD / SSLMODE", "GaussDB 连接（端口一般 8000）"],
           ["数据库", "POLARDB_HOST / PORT / USER / DB / PASSWORD / SSLMODE", "PolarDB PG 连接（5432）"],
           ["数据库", "POLARDB_MYSQL_HOST / PORT / USER / DB / PASSWORD / SSLMODE", "PolarDB MySQL 连接（3306）"],
           ["数据库", "GAUSSDB_SCHEMA / DB_SCHEMA / POLARDB_SCHEMA", "目标 schema；不填用库默认。public 无建表权限时必须填，启动会核对 current_schema()"],
           ["数据库", "GAUSSDB_UPSERT_MODE", "auto / native / duplicate / fallback。GaussDB 2.x 无 ON CONFLICT 时 auto 自动走两步法"],
           ["数据库", "GAUSSDB_RETURNING_MODE", "auto / native / lookup。内核不确定时 auto 按 lookup（先写后查）"],
           ["数据库", "GAUSSDB_JSON_MODE", "auto / jsonb / json / text。jsonb 不可用时逐档回落，不改已有表结构"],
           ["数据库", "GAUSSDB_INDEX_MODE", "auto / native / fallback。不支持 CREATE INDEX IF NOT EXISTS 时按定义比对"],
           ["数据库", "DB_CAPABILITY_PROBE", "auto / off。off 时全部能力按未知处理，走最保守路径"],
           ["数据库", "DB_POOL_MAX / DB_POOL_MIN", "连接池大小"],
           ["Redis", "REDIS_HOST / PORT / DB / PASSWORD", "计数与心跳"],
           ["检索", "SEARCH_URL / USER / PASSWORD / INSECURE", "Elasticsearch 连接"],
           ["检索", "SEARCH_SHARDS / SEARCH_REPLICAS / SEARCH_TIMEOUT / SEARCH_READY_TIMEOUT", "索引与超时"],
           ["消息队列", "MQ_TYPE", "activemq / rocketmq / kafka"],
           ["消息队列", "ACTIVEMQ_HOST / PORT / USER / PASSWORD / QUEUE / DEST_TYPE / PERSISTENT", "ActiveMQ（61613）"],
           ["消息队列", "ROCKETMQ_NAMESRV / TOPIC / GROUP", "RocketMQ"],
           ["消息队列", "KAFKA_BROKER / TOPIC_RAW / SECURITY_PROTOCOL / SASL_*", "Kafka"],
           ["消息队列", "MQ_CONSUMER_ENABLED / START / BATCH / GROUP", "消费端行为"],
           ["聚合", "AGG_ENGINE / CLICKHOUSE_*", "默认 es；未部署 ClickHouse 时留空"],
           ["接入", "INGEST_MAX_BATCH / INGEST_MAX_PAYLOAD / INGEST_COLLECTOR_KEYS / INGEST_API_KEYS", "批量与凭证"],
           ["服务间", "AGENT_SERVICE_URL / ALARM_SERVICE_URL / AI_INGEST_META_URL / AGENT_INGEST_URL", "集群内 DNS 地址"],
           ["认证", "JWT_SECRET / JWT_ALGORITHM / ACCESS_TOKEN_EXPIRE_MINUTES", "令牌签发（8 个服务一致）"],
           ["认证", "AUTH_SEED_ADMIN_PASSWORD", "首次播种 admin 口令"]],
          [3.0, 9.4, 6.4])

    h1(doc, "附录 B 命令速查")
    code(doc, "kubectl -n ruilog-managed get pods -w                       # 看启动过程\n"
              "kubectl -n ruilog-managed logs deploy/<服务> --tail=100       # 看日志\n"
              "kubectl -n ruilog-managed describe pod <pod>                  # 看事件\n"
              "kubectl -n ruilog-managed rollout restart deploy/<服务>       # 改配置后重启\n"
              "kubectl -n ruilog-managed port-forward svc/web 18080:80       # 本地打开页面\n"
              "kubectl -n ruilog-managed exec deploy/ingest-service -- env | grep -i mq   # 看生效配置")

    h1(doc, "附录 C 版本记录")
    table(doc, ["版本", "日期", "内容"],
          [["0.2.0 / V1.0", "2026-12-11", "Java 版首版交付：8 服务 + 前端、149 端点对齐、三套清单"],
           ["0.2.1 / V1.0", DATE, "配置改为 Nacos 模式、补 nacos 配置模板与启动清单、ActiveMQ/云 Redis 口径对齐、去掉 GaussDB 代理"],
           ["0.2.1 / V1.0", "2026-12-13", "新增 MySQL 方言支持：PolarDB MySQL 5.7/8.0 与 GaussDB 共用一套代码与镜像，按 DB_DIALECT 切换"],
           [f"{VERSION} / V1.0", DATE, "GaussDB 兼容加固：UPSERT 两步法（事务+保存点）、RETURNING 先写后查、JSONB/JSON/TEXT 三档、索引按定义比对、"
                                       "schema 强校验、初始化分级与 /health/ready 闸门；镜像命名对齐 ruilog-backend / ruilog-web"]],
          [3.6, 3.4, 11.8])

    out.parent.mkdir(parents=True, exist_ok=True)
    doc.save(out)


# ---------------------------------------------------------------------------
# 产品功能说明书
# ---------------------------------------------------------------------------

def feature_doc(out: Path) -> None:
    doc = init_doc()
    cover(doc, "瑞行·日志", "产品功能说明书")
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    set_font(p.add_run("——基于 Java 版 " + VERSION + "（交付文档 " + DOC_VERSION + "）"), BODY_FONT, 12)

    h1(doc, "1 产品概述")
    h2(doc, "1.1 产品定位")
    para(doc, "瑞行·日志是面向企业内网的多租户日志平台：统一接收主机、容器、中间件与应用日志，"
              "提供秒级检索、聚合分析、看板、告警与自然语言问答，并以租户为边界做数据隔离。")
    para(doc, "Java 版是原 Python 版的重构实现，目标很明确：接口契约、前端页面、数据表结构完全不变，"
              "只换实现语言与运行时，让现场交付统一到 Java 技术栈上。")

    h2(doc, "1.2 本期建设进展")
    bullet(doc, "**功能对齐完成**：8 个后端服务、149 个端点、15 个页面全部实现，前端零改动直接复用。")
    bullet(doc, "**部署形态收敛**：一个后端镜像跑 8 个服务，去掉 GaussDB 认证代理，云上统一走 Nacos 配置。")
    bullet(doc, "**交付物齐备**：四套云上部署手册、功能说明书、双架构离线镜像、三套清单与配置模板。")

    h2(doc, "1.3 本文档适用范围与阅读方法")
    para(doc, "本文面向产品、测试与运维人员，说明这个系统有哪些功能、每个页面能做什么、数据怎么流动。"
              "部署步骤看同目录下的四份部署手册，本文不重复讲装机器。")
    para(doc, "建议读法：第 2 章看整体架构与菜单，第 3 章跟着走一遍登录与首次使用，第 4 章按功能域查阅，"
              "第 5 章看三个端到端场景。")

    h2(doc, "1.4 常用术语")
    table(doc, ["术语", "含义"],
          [["租户", "数据隔离的最小单位，一个租户一份索引 logs-<租户>、一套用户与告警规则"],
           ["采集器 / 采集端", "部署在被采集主机或集群上的 fluent-bit 及其平台侧管理对象"],
           ["PPL", "平台的管道查询语言，形如 source=* | where level='ERROR' | stats count() by host"],
           ["解析规则", "把原始日志切成字段的规则（grok / json / 多行合并）"],
           ["告警规则", "阈值 + 时间窗口 + 通知方式，命中后生成告警事件"],
           ["数据源", "一类日志来源的抽象（应用、数据库、中间件、网络设备等）"],
           ["自监测", "平台对自身 8 个组件与链路的健康检查与诊断"]],
          [4.0, 14.8])

    h1(doc, "2 产品功能架构")
    h2(doc, "2.1 总体功能架构")
    para(doc, "按「接入 — 存储 — 分析 — 处置 — 管理」五层组织：")
    bullet(doc, "**接入层**：HTTP 批量、采集器通道、Syslog；解析管线做切分、富化、级别归一。")
    bullet(doc, "**存储层**：Elasticsearch 按租户分索引；消息队列做写入缓冲与削峰。")
    bullet(doc, "**分析层**：检索、PPL 统计、直方图、看板聚合。")
    bullet(doc, "**处置层**：告警规则评估、事件生命周期、通知与关联检索。")
    bullet(doc, "**管理层**：租户、用户角色、数据源、解析规则、采集端、模型配置、系统设置。")

    h2(doc, "2.2 用户角色与功能可见性")
    table(doc, ["角色", "可见范围", "典型操作"],
          [["平台管理员", "全部租户 + 平台级配置", "建租户、配模型、改存储策略、看自监测"],
           ["租户管理员", "本租户", "配解析规则、建告警规则、管本租户用户"],
           ["普通查看者", "本租户只读", "检索日志、看看板、处理告警"]],
          [4.4, 6.4, 8.0])

    h2(doc, "2.3 技术栈与系统架构")
    table(doc, ["层", "选型", "说明"],
          [["前端", "Vue 单页 + nginx", "一个镜像，网关配置运行期渲染"],
           ["后端", "Spring Boot 3.2 + JDK 17 + MyBatis-Plus", "8 个服务，一个镜像，SERVICE_NAME 选择"],
           ["数据库", "PostgreSQL（GaussDB / PolarDB PG）+ MySQL（PolarDB MySQL 5.7/8.0）", "一套 SQL，按 DB_DIALECT 运行期改写；服务启动自建表"],
           ["检索", "Elasticsearch 8.x / 7.10.2", "手写 HTTP 客户端，DSL 可对照排障"],
           ["缓存", "Redis 5.0", "心跳计数与短期状态"],
           ["消息队列", "ActiveMQ / RocketMQ / Kafka", "写入缓冲，三选一"],
           ["配置", "Nacos（云上）/ ConfigMap（PaaS）", "启动时加载，CONFIG_SOURCE 切换"]],
          [3.4, 7.4, 8.0])

    h2(doc, "2.4 菜单与页面导航")
    table(doc, ["一级菜单", "页面", "做什么"],
          [["总览", "运行总览", "写入量、活动告警、检索 P95、来源健康度"],
           ["总览", "自监测总览", "组件健康、全链路拓扑、一键诊断"],
           ["日志", "日志检索", "关键字/PPL 检索、直方图、上下文、保存视图"],
           ["日志", "数据源", "数据源 CRUD、启停、健康巡检"],
           ["日志", "解析规则", "grok/json/多行规则，支持试解析与重放"],
           ["看板", "仪表盘", "配置化图表与明细表"],
           ["告警", "告警事件", "事件列表、详情、关闭、关联检索"],
           ["告警", "告警规则", "规则模板与租户规则、静默与维护期"],
           ["采集", "采集端管理", "主机与容器采集器、接入包、升级任务"],
           ["智能", "AI 能力配置", "模型接入、能力注册、连通性探测"],
           ["智能", "智能问答", "自然语言转 PPL 并执行"],
           ["系统", "租户管理 / 用户角色 / 日志空间 / 系统设置", "租户、用户、索引、平台参数"]],
          [2.6, 6.8, 9.4])

    h1(doc, "3 快速开始")
    h2(doc, "3.1 登录与界面认识")
    steps(doc, [
        "浏览器打开网关地址，用 admin 与初始口令登录。",
        "首次登录先看右上角租户切换：平台管理员可切所有租户，其他角色只能看自己租户。",
        "左侧菜单按角色裁剪；看不到的菜单不是故障，是权限没给。",
        "顶栏搜索框可全局跳转（主机、规则、看板）。",
    ])

    h2(doc, "3.2 首次使用推荐路径")
    steps(doc, [
        "「租户管理」确认租户，没有就新建一个业务租户。",
        "「用户角色」建账号并分配角色。",
        "「采集端管理」签发凭证，下载接入包装到目标主机。",
        "「数据源」确认主机已登记、归属租户正确。",
        "「解析规则」按日志格式建一条规则，用试解析验证字段。",
        "「日志检索」确认能查到数据。",
        "「告警规则」建两条基础规则（错误日志突增、来源断流）。",
        "「仪表盘」建一个业务看板。",
    ])

    h2(doc, "3.3 租户与数据范围")
    para(doc, "所有查询都会被强制加上租户条件。切租户等于换数据范围：索引、看板、告警、采集端都跟着变。"
              "跨租户直接调接口返回 403，租户不存在返回 404，不会串数据。")

    h1(doc, "4 功能介绍")
    h2(doc, "4.1 登录")
    bullet(doc, "账号口令登录，签发 JWT，默认 24 小时有效（ACCESS_TOKEN_EXPIRE_MINUTES 可配）。")
    bullet(doc, "口令过期或改密后旧 token 立即失效。")
    h2(doc, "4.2 运行总览")
    bullet(doc, "四张指标卡：今日写入、活动告警、检索 P95、覆盖主机，各带环比与状态。")
    bullet(doc, "趋势图与来源 TopN；数据 30 秒缓存，刷新不会打穿后端。")
    h2(doc, "4.3 自监测总览")
    bullet(doc, "8 个组件（数据库、ES、Redis、MQ、各服务）健康与延迟。")
    bullet(doc, "全链路拓扑：采集 → 网关 → 队列 → 消费 → 存储，节点异常直接标红并给原因。")
    bullet(doc, "一键诊断输出可执行的排查建议，不是只报个错。")
    h2(doc, "4.4 日志检索")
    bullet(doc, "关键字 + 字段过滤 + 时间范围；支持 PPL 语句（where / stats / fields / sort / head）。")
    bullet(doc, "直方图按时间分桶，点击柱子二次过滤；结果可切换表格与原始 JSON。")
    h3(doc, "4.4.1 日志详情")
    para(doc, "点开任意一条，右侧抽屉展示全部字段、原始报文、同 traceId 的链路、同主机前后日志入口。")
    h3(doc, "4.4.2 更多上下文日志")
    para(doc, "按时间点向前/向后各取 N 条，N 可调（默认 20），用于看清一次异常前后的完整过程。")
    h3(doc, "4.4.3 ChatPPL 智能检索")
    para(doc, "用自然语言描述想查什么，模型生成 PPL，经结构、白名单、租户、写操作四道闸门校验后才执行；"
              "生成的语句会显示出来，可改可复用，不会偷偷跑一条你没看见的查询。")
    h3(doc, "4.4.4 告警关联检索")
    para(doc, "从告警事件跳到检索时，用规则里的真实字段生成过滤条件，保证查到的就是触发告警的那批日志。")
    h2(doc, "4.5 仪表盘")
    bullet(doc, "看板由图表组成，支持折线、柱状、饼图、单值、表格、TopN、热力、时间线八类。")
    bullet(doc, "每个图独立取数，单个图出错只降级该图并给出原因，整页不白屏。")
    h2(doc, "4.6 告警事件")
    bullet(doc, "事件列表按状态、级别、租户过滤；详情含触发值、规则、时间线、处理记录。")
    bullet(doc, "支持关闭、标记误报、转维护；关闭后可一键关联检索定位根因。")
    h2(doc, "4.7 告警规则")
    bullet(doc, "平台内置规则模板（错误突增、来源断流、慢查询堆积等），租户可基于模板建规则。")
    bullet(doc, "规则含阈值、比较方式、时间窗口、静默窗口、通知方式；支持维护期不告警。")
    h2(doc, "4.8 数据源")
    bullet(doc, "按类型管理数据源（应用、数据库、中间件、网络设备），可启停。")
    bullet(doc, "健康巡检按周期判断数据是否断流，断流生成事件；未登记主机按拒绝策略处理并给出原因。")
    h2(doc, "4.9 解析规则")
    bullet(doc, "支持 grok、json、多行合并三类；带试解析，输入样例即时看切分结果。")
    bullet(doc, "支持历史重放（dryRun），先看影响再启用，避免改规则把历史数据洗坏。")
    h2(doc, "4.10 Agent 管理")
    bullet(doc, "主机与容器两类采集器统一管理，显示版本、状态、最后心跳、日志速率。")
    bullet(doc, "配置下发与指令确认；升级任务按 delivered / acked 算进度，没确认的不算成功。")
    bullet(doc, "接入包一键生成，凭证只明文返回一次。")
    h2(doc, "4.11 AI 能力配置")
    bullet(doc, "按平台级维护模型接入（地址、密钥、模型名），密钥落库只留掩码。")
    bullet(doc, "能力注册决定哪些页面能用智能功能；可在线探测连通性，不通直接给原因。")
    h2(doc, "4.12 租户管理")
    bullet(doc, "租户 CRUD、启停、配额；停用租户的查询直接拒绝。")
    h2(doc, "4.13 用户角色")
    bullet(doc, "用户 CRUD、重置口令、分配角色；角色绑定菜单与操作权限。")
    h2(doc, "4.14 日志空间")
    bullet(doc, "按租户看索引规模、文档数、保留期；可触发别名滚动与老索引清理。")
    h2(doc, "4.15 系统设置")
    bullet(doc, "平台参数、存储与索引策略、字典维护、审计日志查询。")

    h1(doc, "5 端到端使用场景")
    h2(doc, "5.1 场景一：接入一台新主机并验证日志")
    steps(doc, [
        "「采集端管理」新建主机，选模板，签发凭证并下载接入包。",
        "把包传到主机执行 install.sh，确认进程起来（systemctl status ruilog-agent）。",
        "平台侧状态变运行中，日志速率开始增长。",
        "「日志检索」按 host 过滤，能看到该主机日志。",
        "「解析规则」为新格式建规则，用试解析确认字段切对了再启用。",
    ])
    h2(doc, "5.2 场景二：从告警到定位根因")
    steps(doc, [
        "「告警事件」看到错误日志突增，点进详情看触发值与时间点。",
        "点「关联检索」，平台按规则真实字段生成过滤条件，落到检索页。",
        "按 traceId 追同一次请求的全链路日志，用「更多上下文」看前后 N 条。",
        "定位到某个下游超时后，在事件里写处理记录并关闭；必要时加静默避免重复打扰。",
    ])
    h2(doc, "5.3 场景三：新建一个业务看板")
    steps(doc, [
        "「仪表盘」新建看板，选择租户与时间范围。",
        "加折线图（错误量趋势）、单值图（今日写入）、TopN（来源主机），每图配 PPL。",
        "保存后在看板列表可见；单图数据源异常时只有该图显示降级提示。",
    ])

    h1(doc, "6 版本说明与已知限制")
    para(doc, "本版 " + VERSION + "（文档 " + DOC_VERSION + "）覆盖 Python 版全部功能与 149 个端点，"
              "接口路径、请求体、返回字段、错误结构（detail）逐一对齐，前端零改动。")
    bullet(doc, "已知限制：数据库支持 PostgreSQL 与 MySQL 两类协议（DB_DIALECT 切换）；MySQL 下建库需 utf8mb4。")
    bullet(doc, "已知限制：配置启动时加载，改 Nacos 需滚动重启。")
    bullet(doc, "已知限制：MQ 不可用时写入降级直写 ES，返回 degraded=true。")
    bullet(doc, "已知限制：智能问答依赖外部模型可达，内网不通时只有规则类功能可用。")

    out.parent.mkdir(parents=True, exist_ok=True)
    doc.save(out)


def main() -> int:
    outdir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2] / "docs"
    outdir.mkdir(parents=True, exist_ok=True)

    written = []
    for key, prof in PROFILES.items():
        f = outdir / f"瑞行·日志_{prof['doc']}_{DOC_VERSION}.docx"
        deploy_doc(prof, f)
        written.append(f)

    feat = outdir / f"瑞行·日志_产品功能说明书_{DOC_VERSION}.docx"
    feature_doc(feat)
    written.append(feat)

    for f in written:
        print(f"[doc] {f.name} {f.stat().st_size // 1024} KB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
