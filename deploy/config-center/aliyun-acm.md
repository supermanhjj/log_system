# 阿里云 ACM 落地

不是必做项：清单已用 ConfigMap + Secret 注入全部变量，ACM 只是把非密钥项集中管理。

1. ACM 控制台创建命名空间 `ruilog`，DataId `ruilog-application`，格式 YAML。
2. 把 `ruilog-application.yaml` 改成阿里云取值后导入：`db.dialect=mysql`、`mysql.host` 指向 PolarDB MySQL 5.7、`search.engine=elasticsearch`、`mq.type=rocketmq`。
3. 应用侧引用方式二选一：
   - 控制台把 ACM 配置注入为环境变量（推荐，不用改镜像）；
   - 或在 Deployment 里加 initContainer 拉取 ACM 配置写进环境变量文件。
4. 密码不进 ACM：`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`SEARCH_PASSWORD`、`JWT_SECRET` 放 KMS 托管的 Secret。
