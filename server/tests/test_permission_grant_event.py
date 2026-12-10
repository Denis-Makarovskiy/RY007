"""ADR-005 п. 12: событие выдачи права агентом принимается сервером (иначе вся пачка сигналов отвергается)."""
from ry007 import schemas, signals


def test_permission_grant_event_accepted():
    batch = schemas.SignalBatchIn.model_validate({"events": [
        {"type": "agent_event", "name": "permission_grant_applied", "reason": "access_fine_location",
         "occurred_at": "2026-12-10T19:00:00Z"}]})
    assert batch.events[0].name == "permission_grant_applied"
    assert "permission_grant_applied" in signals._AGENT_INFO
