# 华为云 CSE 落地

> 本文件是 ConfigMap/Secret 回退方式的 CSE 参考。华为云测试环境若使用 Nacos，按 `docs/瑞行·日志_华为云CCE_Nacos部署手册_V1.4.docx` 和 `nacos/ruilog-application-huawei.yaml` 执行，不使用 CSE。

不是必做项：清单已用 ConfigMap + Secret 注入全部变量，CSE 只是把非密钥项集中管理。

1. CSE 控制台创建配置项 `ruilog-application`，格式 YAML，微服务/应用名填 `ruilog`。
2. 把 `ruilog-application.yaml` 改成华为云取值后导入：`db.dialect=gaussdb`，`gaussdb.port=8000`，
   `search.engine=elasticsearch`（CSS 选 Elasticsearch 8.x 引擎，兼容 7.10.2），`mq.type=activemq` 或 `kafka`。
3. 应用侧引用：ServiceStage 组件的「环境变量 → 配置项引用」，或在 Deployment 里加 initContainer 拉取。
4. 密码不进 CSE：`GAUSSDB_PASSWORD`、`REDIS_PASSWORD`、`SEARCH_PASSWORD`、`KAFKA_SASL_PASSWORD`、
   `JWT_SECRET` 放 DEW 托管的 Secret。
