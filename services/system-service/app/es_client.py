"""把共享 ES 网关绑定到本服务：业务代码只 import 这里。

共享实现放在 services/es_gateway.py（与 ruilog_db.py 同一位置），
各服务镜像都会 COPY services/，因此这里只需补一下 sys.path。
"""
import os
import sys

_SERVICES_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
if _SERVICES_DIR not in sys.path:
    sys.path.insert(0, _SERVICES_DIR)

from es_gateway import DETAIL_RETENTION_POLICY, EsClient, SearchError, bulk  # noqa: E402,F401
