"""Acceptance checks must also execute when Python is optimized."""

def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def audit_ok(row: dict) -> bool:
    return all(row.get(key) == 0 for key in (
        "capacity_violations", "duplicate_assignments", "queue_processing_failures"))
