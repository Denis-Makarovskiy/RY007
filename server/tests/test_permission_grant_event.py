"""ADR-005 п. 12: событие выдачи права агентом принимается сервером (иначе вся пачка сигналов отвергается)."""
from ry007 import schemas, signals


def test_permission_grant_event_accepted():
    batch = schemas.SignalBatchIn.model_validate({"events": [
        {"type": "agent_event", "name": "permission_grant_applied", "reason": "access_fine_location",
         "occurred_at": "2026-12-10T19:00:00Z"}]})
    assert batch.events[0].name == "permission_grant_applied"
    assert "permission_grant_applied" in signals._AGENT_INFO


def test_location_fix_event_accepted():
    """ADR-015: источник точки (fused | network | gps | last) принимается и учтён в списке информационных событий."""
    batch = schemas.SignalBatchIn.model_validate({"events": [
        {"type": "agent_event", "name": "location_fix", "reason": "network", "occurred_at": "2026-12-10T19:00:00Z"}]})
    assert batch.events[0].name == "location_fix" and batch.events[0].reason == "network"
    assert "location_fix" in signals._AGENT_INFO
