package com.nari.ruilog.agent.pkg;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 接入包渲染（Python agent_package.py 移植）：把「下载接入配置」从单文件模板
 * 升级为可直接落地的 tar.gz。
 *
 * <p>两种形态对应仓库里真实跑通的两条链路：host（业务主机 / 物理机，tail 多路日志 + env 注入）
 * 与 container（K8s DaemonSet，tail /var/log/containers/*.log，CRI 拆包 + 多行分帧）。
 *
 * <p>三条硬约束（上一版单文件 conf 不可用的根因，改动时别退回去）：
 * 1. 自包含：parsers.conf 随包下发，不依赖平台镜像里的 app_log parser；
 * 2. 地址可注入：不写死 agent-service / ingest-service；
 * 3. 凭证不留中文占位符：未签发时用 ASCII 的 REPLACE_ME_WITH_COLLECTOR_KEY 显式占位。
 *
 * <p>占位手法用 @@KEY@@：配置正文里既有 JSON 花括号又有 Fluent Bit 的 ${ENV}，
 * str.format / Template 两种插值语法都会打架。
 */
public final class AgentPackage {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ------------------------------------------------------------------
    // 模板
    // ------------------------------------------------------------------
    private static final String PARSERS_HOST = """
            # =============================================================================
            # RuiLog 主机采集 · parser 集（随接入包下发，不依赖平台镜像）
            # 只做字段抽取，不在这里做租户归属；归属由 ingest-service 判定。
            # =============================================================================
            [PARSER]
                Name        ruilog_json
                Format      json
                Time_Key    time
                Time_Format %Y-%m-%dT%H:%M:%S.%L

            [PARSER]
                Name        ruilog_syslog
                Format      regex
                Time_Key    event_time
                Time_Format %b %d %H:%M:%S
                Time_Offset +0800
                Regex       ^(?<raw>(?<event_time>[A-Z][a-z]{2}\\s+\\d{1,2}\\s+\\d{2}:\\d{2}:\\d{2})\\s+(?<host>\\S+)\\s+(?<facility>[a-z0-9]+)\\.(?<severity_name>[a-z]+)\\s+(?<source>[^:]+):\\s?(?<message>[\\s\\S]*))$

            [PARSER]
                Name        ruilog_nginx_access
                Format      regex
                Time_Key    event_time
                Time_Format %d/%b/%Y:%H:%M:%S %z
                Regex       ^(?<raw>(?<remote_addr>\\S+)\\s+-\\s+(?<remote_user>\\S+)\\s+\\[(?<event_time>[^\\]]+)\\]\\s+"(?<request>[^"]*)"\\s+(?<status>\\d{3})\\s+(?<body_bytes>\\S+)\\s+"(?<referer>[^"]*)"\\s+"(?<user_agent>[^"]*)")$

            [PARSER]
                Name        ruilog_nginx_error
                Format      regex
                Time_Key    event_time
                Time_Format %Y/%m/%d %H:%M:%S
                Time_Offset +0800
                Regex       ^(?<raw>(?<event_time>\\d{4}/\\d{2}/\\d{2}\\s+\\d{2}:\\d{2}:\\d{2})\\s+\\[(?<level>\\w+)\\]\\s+(?<pid>\\d+)#(?<tid>\\d+):\\s+\\*?(?<conn_id>\\d+)?\\s*(?<message>[\\s\\S]*))$
            """;

    private static final String PARSERS_CONTAINER = """
            # =============================================================================
            # RuiLog 容器采集 · parser 集
            # CRI 格式：time stream logtag log。不配这个 parser，整行会进 message，
            # 服务端 grok 全部失效；多行分帧也必须在拆出 log 字段之后做。
            # =============================================================================
            [PARSER]
                Name        cri
                Format      regex
                Regex       ^(?<time>[^ ]+) (?<stream>stdout|stderr) (?<logtag>[^ ]*) (?<log>.*)$
                Time_Key    time
                Time_Format %Y-%m-%dT%H:%M:%S.%L%z

            # ---- 多行分帧：堆栈/异常续行并入首行，否则一条异常会被拆成几十条日志 ----
            # 判据：首行以「时间戳 + 级别」开头；后续不以时间戳开头的行都属于上一条。
            [MULTILINE_PARSER]
                Name          ruilog-java
                Type          regex
                Flush_Timeout 1000
                Rule          "start_state" "/(?<time>[0-9]{4}-[0-9]{2}-[0-9]{2}[^ ]*)[ ]+(?<level>[A-Z]+)[ ]+(?<message>.*)/" "cont"
                Rule          "cont" "/(?![0-9]{4}-[0-9]{2}-[0-9]{2})(?<message>.*)/" "cont"

            [MULTILINE_PARSER]
                Name          ruilog-go
                Type          regex
                Flush_Timeout 1000
                Rule          "start_state" "/(?<time>[0-9]{4}-[0-9]{2}-[0-9]{2}[^ ]*)[ ]+(?<message>.*)/" "cont"
                Rule          "cont" "/(?![0-9]{4}-[0-9]{2}-[0-9]{2})(?<message>.*)/" "cont"

            [MULTILINE_PARSER]
                Name          ruilog-python
                Type          regex
                Flush_Timeout 1000
                Rule          "start_state" "/(?<time>[0-9]{4}-[0-9]{2}-[0-9]{2}[^ ]*)[ ]+(?<level>[A-Z]+)[ ]+(?<message>.*)/" "cont"
                Rule          "cont" "/(?![0-9]{4}-[0-9]{2}-[0-9]{2})(?<message>.*)/" "cont"
            """;

    private static final String HOST_CONF = """
            # =============================================================================
            # RuiLog 主机采集 Agent（Fluent Bit）— 由平台按参数生成
            # 目标主机 : @@HOSTNAME@@
            # 目标租户 : @@TENANT@@
            # 生成时间 : @@GENERATED_AT@@
            #
            # 安装：见同目录 README.md；配置项全部通过 agent.env 注入，不要改本文件里的
            # ${VAR}，改 env 后 systemctl restart ruilog-agent 即可生效。
            # =============================================================================
            [SERVICE]
                Flush                     1
                Daemon                    off
                Log_Level                 info
                HTTP_Server               On
                HTTP_Listen               0.0.0.0
                HTTP_Port                 2020
                Parsers_File              /etc/ruilog/parsers.conf
                storage.path              /var/lib/ruilog/buffer/
                storage.sync              normal
                storage.max_chunks_up     128

            # ---- 管控心跳：每 30s 上报，服务端以接收时刻判定在线 ----
            # hostname / tenant 在生成时写死，避免依赖 env 插值；改主机名请重新下载接入包。
            [INPUT]
                Name         dummy
                Tag          agent.heartbeat
                Dummy        {"hostname":"@@HOSTNAME@@","tenant":"@@TENANT@@","version":"@@VERSION@@","os":"linux","status":"online"}
                Interval_Sec 30

            [OUTPUT]
                Name         http
                Match        agent.heartbeat
                Host         ${AGENT_HOST}
                Port         ${AGENT_PORT}
                URI          /heartbeat
                Format       json
                Header       Content-Type application/json
                Retry_Limit  False

            # ---- 业务日志：应用直接输出的一行一条 JSON ----
            [INPUT]
                Name              tail
                Tag               ruilog.business.json
                Path              "@@APP_LOG_JSON@@"
                Parser            ruilog_json
                Path_Key          src_file
                Read_from_head    true
                DB                /var/lib/ruilog/business-json.db
                Buffer_Chunk_Size 256K
                Buffer_Max_Size   8M
                Mem_Buf_Limit     32M
                Rotate_Wait       5
                Skip_Long_Lines   On

            # ---- 业务日志：普通文本 ----
            [INPUT]
                Name              tail
                Tag               ruilog.business.text
                Path              "@@APP_LOG_TEXT@@"
                Exclude_Path      "@@APP_LOG_JSON@@"
                Path_Key          src_file
                Read_from_head    true
                DB                /var/lib/ruilog/business-text.db
                Buffer_Chunk_Size 256K
                Buffer_Max_Size   8M
                Mem_Buf_Limit     32M
                Rotate_Wait       5
                Skip_Long_Lines   On

            # ---- 系统日志：Debian/Ubuntu 用 syslog，RHEL/CentOS 改 SYSLOG_PATH=messages ----
            [INPUT]
                Name              tail
                Tag               ruilog.system.syslog
                Path              "@@SYSLOG_PATH@@"
                Parser            ruilog_syslog
                Path_Key          src_file
                Read_from_head    true
                DB                /var/lib/ruilog/system-syslog.db
                Buffer_Chunk_Size 128K
                Buffer_Max_Size   4M
                Mem_Buf_Limit     20M
                Rotate_Wait       5

            # ---- nginx access / error（路径不存在时 tail 会等待，不影响其他输入）----
            [INPUT]
                Name              tail
                Tag               ruilog.middleware.nginx_access
                Path              "@@NGINX_ACCESS_PATH@@"
                Parser            ruilog_nginx_access
                Path_Key          src_file
                Read_from_head    true
                DB                /var/lib/ruilog/nginx-access.db
                Buffer_Chunk_Size 256K
                Buffer_Max_Size   8M
                Mem_Buf_Limit     16M
                Rotate_Wait       5

            [INPUT]
                Name              tail
                Tag               ruilog.middleware.nginx_error
                Path              "@@NGINX_ERROR_PATH@@"
                Parser            ruilog_nginx_error
                Path_Key          src_file
                Read_from_head    true
                DB                /var/lib/ruilog/nginx-error.db
                Buffer_Chunk_Size 128K
                Buffer_Max_Size   4M
                Mem_Buf_Limit     16M
                Rotate_Wait       5

            # ---- 来源元数据：采集端只打"可信部署元数据"，不注入 tenant_id ----
            # 租户由 ingest-service 推导（hosts 台账 > 文件名），注入值不参与最终归属。
            [FILTER]
                Name    record_modifier
                Match   ruilog.business.*
                Record  log_class   business
                Record  source_type app
                Record  app         ${APP_NAME}
                Record  host        ${HOST_NAME}
                Record  cluster_id  ${CLUSTER_ID}

            [FILTER]
                Name    record_modifier
                Match   ruilog.system.*
                Record  log_class   system
                Record  source_type syslog
                Record  app         linux
                Record  cluster_id  ${CLUSTER_ID}

            [FILTER]
                Name    record_modifier
                Match   ruilog.middleware.nginx_access
                Record  log_class   middleware
                Record  source_type nginx-access
                Record  app         nginx
                Record  host        ${HOST_NAME}
                Record  cluster_id  ${CLUSTER_ID}

            [FILTER]
                Name    record_modifier
                Match   ruilog.middleware.nginx_error
                Record  log_class   middleware
                Record  source_type nginx-error
                Record  app         nginx
                Record  host        ${HOST_NAME}
                Record  cluster_id  ${CLUSTER_ID}

            # ---- 统一上报接入网关 ----
            # Retry_Limit False：网关不可用时持续重试而不是丢数据（旧模板缺这一行，
            # 凭证填错时重试几次就丢）。
            [OUTPUT]
                Name              http
                Match             ruilog.*
                Host              ${INGEST_HOST}
                Port              ${INGEST_PORT}
                URI               @@INGEST_URI@@
                Format            json
                Header            Content-Type application/json
                Header            X-Collector-Key ${COLLECTOR_KEY}
                Retry_Limit       False
            """;

    private static final String CONTAINER_CONF = """
            # =============================================================================
            # RuiLog 容器采集 Agent（DaemonSet 形态）— 由平台按参数生成
            # 节点 / 主机 : @@HOSTNAME@@
            # 目标租户   : @@TENANT@@
            # 生成时间   : @@GENERATED_AT@@
            #
            # 用法：把本文件与 parsers.conf 挂进 Fluent Bit 容器（/fluent-bit/etc/），
            # 并注入 COLLECTOR_KEY / NODE_NAME / INGEST_HOST / INGEST_PORT / CLUSTER_ID。
            # =============================================================================
            [SERVICE]
                Flush                     1
                Daemon                    off
                Log_Level                 info
                Parsers_File              /fluent-bit/etc/parsers.conf
                HTTP_Server               On
                HTTP_Listen               0.0.0.0
                HTTP_Port                 2020
                storage.path              /var/lib/ruilog/buffer/
                storage.sync              normal
                storage.max_chunks_up     128

            [INPUT]
                Name              tail
                Tag               kube.*
                Path              "@@CONTAINER_LOG_GLOB@@"
                Parser            cri
                Path_Key          src_file
                DB                /var/lib/ruilog/containers.db
                Mem_Buf_Limit     64MB
                Skip_Long_Lines   On
                storage.type      filesystem
            @@MULTILINE_FILTER@@
            # 按需追加来源分类标签：采集端只打可信部署元数据，租户由服务端按
            # namespace（容器日志文件名）判定，不在这里注入 tenant_id。
            [FILTER]
                Name              record_modifier
                Match             kube.*
                Record            log_class    business
                Record            source_type  app
                Record            host         ${NODE_NAME}
                Record            cluster_id   ${CLUSTER_ID}

            # ---- 管控心跳：hostname 在生成时写死，与 Agent 管理页一一对应 ----
            [INPUT]
                Name         dummy
                Tag          agent.heartbeat
                Dummy        {"hostname":"@@HOSTNAME@@","tenant":"@@TENANT@@","version":"@@VERSION@@","os":"linux","status":"online"}
                Interval_Sec 30

            [OUTPUT]
                Name         http
                Match        agent.heartbeat
                Host         ${AGENT_HOST}
                Port         ${AGENT_PORT}
                URI          /heartbeat
                Format       json
                Header       Content-Type application/json
                Retry_Limit  False

            [OUTPUT]
                Name              http
                Match             kube.*
                Host              ${INGEST_HOST}
                Port              ${INGEST_PORT}
                URI               @@INGEST_URI@@
                Format            json
                Header            Content-Type application/json
                Header            X-Collector-Key ${COLLECTOR_KEY}
                Retry_Limit       False
            """;

    private static final String MULTILINE_BLOCK = """
            # 多行分帧必须在 CRI 拆包之后：Buffer 不开时跨行堆栈拆不开（实测踩坑）。
            [FILTER]
                Name                  multiline
                Match                 kube.*
                Buffer                On
                multiline.key_content log
                multiline.parser      @@MULTILINE_PARSER@@

            """;

    private static final String HOST_ENV = """
            # RuiLog 主机采集 Agent 环境变量
            # 权限：chmod 600；本文件含采集器凭证，不要提交到代码库。
            # 改完执行：systemctl restart ruilog-agent

            COLLECTOR_KEY=@@COLLECTOR_KEY@@
            HOST_NAME=@@HOSTNAME@@
            INGEST_HOST=@@INGEST_HOST@@
            INGEST_PORT=@@INGEST_PORT@@
            AGENT_HOST=@@AGENT_HOST@@
            AGENT_PORT=@@AGENT_PORT@@
            APP_NAME=@@APP_NAME@@
            CLUSTER_ID=@@CLUSTER_ID@@
            """;

    private static final String INSTALL_SH = """
            #!/bin/sh
            # RuiLog 主机采集 Agent 安装脚本（由平台接入包生成）
            # 前置：已安装 Fluent Bit 5.x（用离线包里的 deb/rpm，本包不含二进制）
            # 用法：sudo sh install.sh
            set -eu

            SRC_DIR=$(cd "$(dirname "$0")" && pwd)
            CONF_DIR=/etc/ruilog
            STATE_DIR=/var/lib/ruilog
            UNIT=/etc/systemd/system/ruilog-agent.service

            if [ "$(id -u)" -ne 0 ]; then
                echo "请用 root 或 sudo 执行" >&2
                exit 2
            fi

            if ! command -v fluent-bit >/dev/null 2>&1; then
                echo "未找到 fluent-bit，请先安装离线包里的 deb/rpm，再执行本脚本" >&2
                exit 2
            fi

            mkdir -p "$CONF_DIR" "$STATE_DIR/buffer"

            # 已有配置先备份，避免重复安装把现场改动冲掉
            STAMP=$(date +%Y%m%d-%H%M%S)
            for f in fluent-bit.conf parsers.conf agent.env; do
                if [ -f "$CONF_DIR/$f" ]; then
                    cp "$CONF_DIR/$f" "$CONF_DIR/$f.bak-$STAMP"
                fi
            done

            cp "$SRC_DIR/fluent-bit.conf" "$CONF_DIR/fluent-bit.conf"
            cp "$SRC_DIR/parsers.conf" "$CONF_DIR/parsers.conf"
            cp "$SRC_DIR/agent.env" "$CONF_DIR/agent.env"
            chmod 600 "$CONF_DIR/agent.env"

            cat > "$UNIT" <<'UNIT_EOF'
            [Unit]
            Description=RuiLog host log collector (Fluent Bit)
            After=network-online.target
            Wants=network-online.target

            [Service]
            Type=simple
            EnvironmentFile=/etc/ruilog/agent.env
            ExecStart=/usr/bin/fluent-bit -c /etc/ruilog/fluent-bit.conf
            Restart=always
            RestartSec=5
            LimitNOFILE=65536

            [Install]
            WantedBy=multi-user.target
            UNIT_EOF

            systemctl daemon-reload
            systemctl enable ruilog-agent >/dev/null 2>&1 || true
            systemctl restart ruilog-agent
            sleep 2
            systemctl --no-pager --lines=0 status ruilog-agent || true
            echo "[ok] 已启动 ruilog-agent；日志查看：journalctl -u ruilog-agent -f"
            """;

    private AgentPackage() {
    }

    // ------------------------------------------------------------------
    // 参数
    // ------------------------------------------------------------------
    /** 一次接入包生成的全部输入；默认值对应集群内采集器的常见形态。 */
    public static final class Params {
        public String hostname;
        public String tenant;
        public String variant = "host";
        public String ingestHost = "ingest-service";
        public int ingestPort = 8000;
        public String agentHost = "agent-service";
        public int agentPort = 8000;
        public String ingestUri = "/ingest/collector";
        public String appName = "";
        public String clusterId = "default";
        public String appLogJson = "/var/log/app/*.json";
        public String appLogText = "/var/log/app/*.log";
        public String syslogPath = "/var/log/syslog";
        public String nginxAccessPath = "/var/log/nginx/access.log";
        public String nginxErrorPath = "/var/log/nginx/error.log";
        public String containerLogGlob = "/var/log/containers/*.log";
        public String multiline = "ruilog-java";
        public String collectorKey = "REPLACE_ME_WITH_COLLECTOR_KEY";
        public String collectorCode;
        public String hostLedger = "skipped";
        public String generatedAt = "";
        public String version = "5.2.0";
        public List<String> extraWarnings = new ArrayList<>();
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------
    private static String sub(String text, Params p, Map<String, String> extra) {
        Map<String, String> repl = new LinkedHashMap<>();
        repl.put("@@HOSTNAME@@", p.hostname);
        repl.put("@@TENANT@@", p.tenant);
        repl.put("@@GENERATED_AT@@", p.generatedAt);
        repl.put("@@VERSION@@", p.version);
        repl.put("@@APP_LOG_JSON@@", p.appLogJson);
        repl.put("@@APP_LOG_TEXT@@", p.appLogText);
        repl.put("@@SYSLOG_PATH@@", p.syslogPath);
        repl.put("@@NGINX_ACCESS_PATH@@", p.nginxAccessPath);
        repl.put("@@NGINX_ERROR_PATH@@", p.nginxErrorPath);
        repl.put("@@CONTAINER_LOG_GLOB@@", p.containerLogGlob);
        repl.put("@@INGEST_URI@@", p.ingestUri);
        repl.put("@@COLLECTOR_KEY@@", p.collectorKey);
        repl.put("@@APP_NAME@@", p.appName == null || p.appName.isEmpty() ? p.hostname : p.appName);
        repl.put("@@CLUSTER_ID@@", p.clusterId);
        repl.put("@@INGEST_HOST@@", p.ingestHost);
        repl.put("@@INGEST_PORT@@", String.valueOf(p.ingestPort));
        repl.put("@@AGENT_HOST@@", p.agentHost);
        repl.put("@@AGENT_PORT@@", String.valueOf(p.agentPort));
        repl.put("@@MULTILINE_PARSER@@", p.multiline);
        if (extra != null) {
            repl.putAll(extra);
        }
        String out = text;
        for (Map.Entry<String, String> e : repl.entrySet()) {
            out = out.replace(e.getKey(), e.getValue() == null ? "" : e.getValue());
        }
        return out;
    }

    public static String renderConf(Params p) {
        if ("container".equals(p.variant)) {
            String multiline = "";
            if (p.multiline != null && !p.multiline.isEmpty() && !"none".equals(p.multiline)) {
                multiline = sub(MULTILINE_BLOCK, p, null);
            }
            return sub(CONTAINER_CONF, p, Map.of("@@MULTILINE_FILTER@@", multiline));
        }
        return sub(HOST_CONF, p, null);
    }

    public static String renderParsers(Params p) {
        return "container".equals(p.variant) ? PARSERS_CONTAINER : PARSERS_HOST;
    }

    public static String renderEnv(Params p) {
        return sub(HOST_ENV, p, null);
    }

    public static String renderInstallSh(Params p) {
        return INSTALL_SH;
    }

    public static String readme(Params p) {
        boolean isHost = "host".equals(p.variant);
        List<String> lines = new ArrayList<>(List.of(
                "# RuiLog 采集端接入包",
                "",
                "- 目标主机：`" + p.hostname + "`",
                "- 目标租户：`" + p.tenant + "`",
                "- 接入形态：" + (isHost ? "业务主机（集群外）" : "集群内容器"),
                "- 生成时间：" + p.generatedAt,
                "",
                "## 包内容",
                "",
                "| 文件 | 用途 |",
                "| --- | --- |",
                "| `fluent-bit.conf` | 采集主配置（心跳 + 日志 + 上报） |",
                "| `parsers.conf` | 随包下发的 parser，目标机不需要平台镜像 |"));
        if (isHost) {
            lines.add("| `agent.env` | 地址与凭证（`chmod 600`，不要入库） |");
            lines.add("| `install.sh` | 安装配置并注册 systemd 服务 |");
        }
        lines.add("| `provision.json` | 本次生成的元数据（凭证编号、台账状态） |");
        lines.add("");

        if (isHost) {
            lines.addAll(List.of(
                    "## 安装步骤",
                    "",
                    "```sh",
                    "# 1) 先装 Fluent Bit 二进制（用离线包里的 deb/rpm，本包不含二进制）",
                    "sudo dpkg -i fluent-bit_5.2.0_*_amd64.deb   # 或 rpm -ivh",
                    "",
                    "# 2) 解包并安装配置",
                    "tar -xzf " + packageName(p),
                    "cd " + packageDir(p),
                    "sudo sh install.sh",
                    "",
                    "# 3) 确认心跳与上报",
                    "systemctl status ruilog-agent --no-pager",
                    "journalctl -u ruilog-agent -n 50 --no-pager",
                    "```",
                    "",
                    "## 必看的三件事",
                    ""));
        } else {
            lines.addAll(List.of(
                    "## 使用步骤",
                    "",
                    "```sh",
                    "# 把两个配置挂进采集器容器（或烤进镜像）",
                    "kubectl -n <ns> create configmap ruilog-agent-conf \\",
                    "  --from-file=fluent-bit.conf --from-file=parsers.conf",
                    "# 需要的环境变量：COLLECTOR_KEY / NODE_NAME（downward API）",
                    "#                INGEST_HOST / INGEST_PORT / CLUSTER_ID",
                    "```",
                    "",
                    "> `NODE_NAME` 必须由 downward API 注入（`fieldRef: metadata.name` 或",
                    "> `spec.nodeName`），否则 host 字段为空，台账无法归属。",
                    "",
                    "## 必看的三件事",
                    ""));
        }

        String credentialLine = p.collectorCode != null
                ? "已签发 `" + p.collectorCode + "`，明文只在本页显示一次；泄露后在平台撤销重发。"
                : "本包未签发凭证，`agent.env` 里是 `REPLACE_ME_WITH_COLLECTOR_KEY`，必须替换后才能上报。";
        lines.add("1. **日志路径**：本包按 `" + p.appLogJson + "`、`" + p.appLogText + "`、`"
                + p.syslogPath + "` 生成，按现场实际路径改 `fluent-bit.conf` 或 `agent.env` 后重启。");
        lines.add("2. **凭证**：" + credentialLine);
        lines.add("3. **归属**：日志归属由 ingest-service 推导，顺序是 "
                + "`K8s namespace > hosts 台账 > 日志文件名`；注入的 `tenant_id` 不参与最终判定。");
        lines.add("");
        lines.add("## 归属检查表");
        lines.add("");
        if ("container".equals(p.variant)) {
            lines.add("- 容器日志：文件名里的 namespace 必须在 `namespace_tenant` 表里有映射，否则整条被拒收；");
            lines.add("- 平台自身组件：host 必须在 `hosts` 台账里。");
        } else {
            String ledger = switch (p.hostLedger == null ? "" : p.hostLedger) {
                case "ok" -> "已自动登记到 hosts 台账";
                case "failed" -> "台账登记失败：请管理员在「数据接入」补登记，否则日志会被拒收";
                case "not_admin" -> "当前账号无台账维护权限，请管理员登记 host → 租户";
                case "skipped" -> "未登记台账：日志文件名必须为 `<租户code>.log` 才能归属";
                default -> p.hostLedger;
            };
            lines.add("- 本次台账状态：**" + ledger + "**；");
            lines.add("- 台账登记后，`host` 字段等于本机主机名的日志才会归属到目标租户；");
            lines.add("- 文件名兜底只认 `<租户code>.log`，其他命名会被当作租户名而拒收。");
        }

        if (p.extraWarnings != null && !p.extraWarnings.isEmpty()) {
            lines.add("");
            lines.add("## 告警");
            lines.add("");
            for (String w : p.extraWarnings) {
                lines.add("- " + w);
            }
        }

        lines.addAll(List.of(
                "",
                "## 校验",
                "",
                "```sh",
                "# 采集端能否连到平台（把地址换成你的网关）",
                "curl -s -o /dev/null -w '%{http_code}\\n' -X POST " + p.ingestHost + ":" + p.ingestPort
                        + p.ingestUri + " \\",
                "  -H 'Content-Type: application/json' \\",
                "  -H 'X-Collector-Key: " + p.collectorKey + "' \\",
                "  -d '[]'",
                "# 期望 200；401 = 凭证无效；500 = 只可能发生在把中文占位符直接当 header 用时",
                "```",
                "",
                "上报成功后在「Agent 管理」能看到该主机心跳；在「数据源 / 检索」能看到日志。",
                ""));
        return String.join("\n", lines);
    }

    private static String provision(Params p) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("hostname", p.hostname);
        data.put("tenant", p.tenant);
        data.put("variant", p.variant);
        data.put("credentialCode", p.collectorCode);
        data.put("credentialIssued", p.collectorCode != null && !p.collectorCode.isEmpty());
        data.put("hostLedger", p.hostLedger);
        data.put("ingest", p.ingestHost + ":" + p.ingestPort + p.ingestUri);
        data.put("heartbeat", p.agentHost + ":" + p.agentPort + "/heartbeat");
        data.put("generatedAt", p.generatedAt);
        data.put("warnings", p.extraWarnings);
        // 手写 2 空格缩进：Jackson 默认 pretty printer 输出 "k" : v 与 "[ ]"，
        // 与 Python json.dumps(indent=2) 的字面形态不一致，交付包内容要能一眼对照
        StringBuilder sb = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, Object> e : data.entrySet()) {
            sb.append("  \"").append(e.getKey()).append("\": ").append(jsonValue(e.getValue(), 2));
            sb.append(++i < data.size() ? ",\n" : "\n");
        }
        return sb.append("}").toString();
    }

    // ------------------------------------------------------------------
    // 打包
    // ------------------------------------------------------------------
    /** 文件名只允许 ASCII 安全字符，避免 Content-Disposition / tar 头踩坑。 */
    public static String safeName(String value) {
        StringBuilder sb = new StringBuilder();
        for (char c : (value == null ? "" : value).toCharArray()) {
            boolean keep = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_';
            sb.append(keep ? c : '-');
        }
        String out = sb.toString();
        while (!out.isEmpty() && "-._".indexOf(out.charAt(0)) >= 0) {
            out = out.substring(1);
        }
        while (!out.isEmpty() && "-._".indexOf(out.charAt(out.length() - 1)) >= 0) {
            out = out.substring(0, out.length() - 1);
        }
        if (out.length() > 60) {
            out = out.substring(0, 60);
        }
        return out.isEmpty() ? "host" : out;
    }

    public static String packageDir(Params p) {
        return "ruilog-agent-" + safeName(p.hostname) + "-" + p.variant;
    }

    public static String packageName(Params p) {
        return packageDir(p) + ".tar.gz";
    }

    /** 生成 tar.gz。文件顺序固定，便于校验与人工检查。 */
    public static byte[] buildPackage(Params p) throws IOException {
        String base = packageDir(p);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("fluent-bit.conf", renderConf(p).getBytes(StandardCharsets.UTF_8));
        files.put("parsers.conf", renderParsers(p).getBytes(StandardCharsets.UTF_8));
        files.put("README.md", readme(p).getBytes(StandardCharsets.UTF_8));
        files.put("provision.json", provision(p).getBytes(StandardCharsets.UTF_8));
        if ("host".equals(p.variant)) {
            files.put("agent.env", renderEnv(p).getBytes(StandardCharsets.UTF_8));
            files.put("install.sh", renderInstallSh(p).getBytes(StandardCharsets.UTF_8));
        }
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            int mode = "agent.env".equals(e.getKey()) ? 0600
                    : "install.sh".equals(e.getKey()) ? 0755 : 0644;
            writeTarEntry(tar, base + "/" + e.getKey(), e.getValue(), mode);
        }
        // tar 结束：两个 512 字节的全零块
        tar.write(new byte[1024], 0, 1024);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gz)) {
            gzip.write(tar.toByteArray());
        }
        return gz.toByteArray();
    }

    /** 最小 USTAR 写入：JDK 只有 gzip 没有 tar，这里手写头，避免为一次下载引入整包依赖。 */
    private static void writeTarEntry(ByteArrayOutputStream out, String name, byte[] content, int mode)
            throws IOException {
        byte[] header = new byte[512];
        putAscii(header, 0, 100, name);
        putOctal(header, 100, 8, mode);
        putOctal(header, 108, 8, 0);
        putOctal(header, 116, 8, 0);
        putOctal(header, 124, 12, content.length);
        putOctal(header, 136, 12, 0);
        header[156] = '0';
        putAscii(header, 257, 6, "ustar");
        header[262] = 0;
        putAscii(header, 263, 2, "00");
        // 校验和：计算时 checksum 字段按 8 个空格处理
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        int sum = 0;
        for (byte b : header) {
            sum += b & 0xFF;
        }
        String chk = String.format("%06o", sum);
        putAscii(header, 148, 6, chk);
        header[154] = 0;
        header[155] = ' ';
        out.write(header, 0, 512);
        out.write(content, 0, content.length);
        int pad = (512 - content.length % 512) % 512;
        if (pad > 0) {
            out.write(new byte[pad], 0, pad);
        }
    }

    private static String jsonValue(Object value, int indent) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (value instanceof Number n) {
            return String.valueOf(n);
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                return "[]";
            }
            String pad = " ".repeat(indent + 2);
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(pad).append(jsonValue(list.get(i), indent + 2));
                sb.append(i + 1 < list.size() ? ",\n" : "\n");
            }
            return sb.append(" ".repeat(indent)).append("]").toString();
        }
        String text = String.valueOf(value);
        StringBuilder sb = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append("\"").toString();
    }

    private static void putAscii(byte[] buf, int offset, int len, String value) {
        byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
        int n = Math.min(raw.length, len);
        System.arraycopy(raw, 0, buf, offset, n);
    }

    private static void putOctal(byte[] buf, int offset, int len, long value) {
        String s = String.format("%0" + (len - 1) + "o", value);
        if (s.length() > len - 1) {
            s = s.substring(s.length() - (len - 1));
        }
        putAscii(buf, offset, len - 1, s);
        buf[offset + len - 1] = 0;
    }
}
