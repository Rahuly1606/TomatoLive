"""Create a local evaluation environment without overwriting existing credentials."""
import base64
import secrets
from pathlib import Path

root = Path(__file__).resolve().parents[1]
settings = {
    "DB_PASSWORD": secrets.token_hex(24),
    "RABBIT_PASSWORD": secrets.token_hex(24),
    "JWT_SECRET": base64.b64encode(secrets.token_bytes(32)).decode("ascii"),
    "PAYMENT_WEBHOOK_SECRET": secrets.token_hex(32),
    "EVAL_ENABLED": "true",
}
template = (root / ".env.example").read_text(encoding="utf-8")
try:
    with (root / ".env").open("x", encoding="utf-8") as output:
        for line in template.splitlines():
            key = line.partition("=")[0]
            print(f"{key}={settings[key]}" if key in settings else line, file=output)
except FileExistsError:
    raise SystemExit("Existing .env left unchanged. Check EVAL_ENABLED=true for the demo.")
print("Created .env for local evaluation. Keep it private.")
