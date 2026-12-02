"""写入侧建索引必须带 ILM 生命周期设置，否则保留期到点不会删数据。"""
from app import index_manager


class _Indices:
    def __init__(self):
        self.created = []

    def exists(self, index, **kw):
        return False

    def exists_alias(self, name, **kw):
        return True

    def create(self, index, body=None, **kw):
        self.created.append((index, body))
        return {}

    def get_alias(self, name=None, ignore=None, **kw):
        return {}

    def update_aliases(self, body, **kw):
        return {}


class _Client:
    def __init__(self):
        self.indices = _Indices()


def test_daily_index_creation_binds_retention_policy():
    index_manager.forget("acme")
    client = _Client()

    target = index_manager.ensure_write_target(client, "acme")

    assert target == "logs-acme-write"
    assert client.indices.created
    body = client.indices.created[0][1]
    assert body["settings"]["index.lifecycle.name"] == index_manager.DETAIL_RETENTION_POLICY
    index_manager.forget("acme")
