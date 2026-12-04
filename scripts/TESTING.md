# 测试约定

单元测试、回归测试、冒烟测试都会向本地环境写入日志样本。这些样本一旦进入 Elasticsearch，
就会被数据源列表的「自动发现」识别成真实来源，显示为健康度 0% 的异常数据源，
也会计入链路统计与看板指标。所以测试数据必须隔离，并且跑完必须清理。

## 硬性约定

1. **测试注入用独立 `cluster_id`**：统一写 `sgcc-test-ci`，不要复用真实环境的 `sgcc-test`。
   数据源自动发现按 `cluster_id` 是否存在做过滤，用独立值可以从源头把测试数据与实际台账分开。

2. **测试消息统一加前缀**：`REGRESSION-`、`NOCH-`、`SMOKE-`。
   清理脚本按前缀精确匹配，不依赖时间窗口。

3. **每次测试结束必须执行清理**：

   ```bash
   ./scripts/cleanup-test-data.sh --dry-run   # 先看命中条数
   ./scripts/cleanup-test-data.sh             # 执行删除
   ```

   脚本会按 `cluster_id=sgcc-test-ci` 或消息前缀删除，并在删除后回显剩余来源分布，
   确认清单里只剩正式登记的来源。

4. **不要只在页面上点「停用」**：停用只是状态覆盖，测试数据仍在索引里，
   依然会进入链路统计和自动发现口径。

## 相关脚本

| 脚本 | 用途 |
|---|---|
| `scripts/run-unit-tests.sh` | 单元测试，结束后应调用清理脚本 |
| `scripts/smoke-es-compat.py` | ES 兼容性冒烟，注入样本需带 `sgcc-test-ci` |
| `scripts/cleanup-test-data.sh` | 清理测试数据，默认删除，`--dry-run` 仅统计 |

## 验证清理是否彻底

```bash
curl -s -u elastic:'RuiLog@2026' --noproxy '*' \
  "http://localhost:9201/logs-i6000-*/_search" -H 'Content-Type: application/json' \
  -d '{"size":0,"aggs":{"src":{"terms":{"field":"source","size":30}}}}'
```

返回的 `source` 里不应再出现 `reg`、`c.s.i.reg.RegressionTest` 这类测试样本名。
