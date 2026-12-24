"""Verify a locally built image with disposable services and synthetic credentials."""
import argparse
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import ProxyHandler, build_opener

ROOT = Path(__file__).resolve().parents[1]
POSTGRES = "postgres:16-alpine@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93"
REDIS = "redis:7-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe"
RABBIT = "rabbitmq:4-alpine@sha256:7238c0fb55d0f18f338b675113e8d09222a2bf9749cd3bccc74e88a8fae99151"


def docker(*args, env=None, check=True):
    return subprocess.run(["docker", *args], check=check, text=True, stdout=subprocess.PIPE,
                          env={**os.environ, **(env or {})}).stdout.strip()


def wait_for(ready, label):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        try:
            if ready():
                return
        except (URLError, OSError):
            pass
        time.sleep(2)
    raise RuntimeError(f"{label} did not become ready")


def smoke(kind, image=None, revision=None):
    image = image or "tomato-phase6:" + kind
    image_id = docker("image", "inspect", "--format", "{{.Id}}", image)
    print(f"Testing {kind} {image_id}", flush=True)
    network = "tomato-smoke-" + secrets.token_hex(8)
    settings = {"JWT_SECRET": base64.b64encode(secrets.token_bytes(32)).decode(),
                "PAYMENT_WEBHOOK_SECRET": secrets.token_hex(32),
                "EVAL_ENABLED": "true", "BOOTSTRAP_ADMIN": "false",
                "GROQ_API_KEY": "", "OPENAI_API_KEY": ""}
    with ExitStack() as stack:
        net_id = docker("network", "create", network)
        stack.callback(docker, "network", "rm", net_id, check=False)

        def start(name, ref, values, *options):
            flags = [flag for key in values for flag in ("--env", key)]
            cid = docker("run", "--detach", "--rm", "--network", network, "--network-alias",
                         name, *flags, *options, ref, env=values)
            stack.callback(docker, "stop", "--time", "10", cid, check=False)
            return cid

        if kind == "api":
            password = secrets.token_hex(24)
            broker_password = secrets.token_hex(24)
            db = start("db", POSTGRES, {"POSTGRES_USER": "tomato", "POSTGRES_PASSWORD": password})
            start("cache", REDIS, {})
            broker = start("broker", RABBIT, {"RABBITMQ_DEFAULT_USER": "tomato",
                                              "RABBITMQ_DEFAULT_PASS": broker_password})
            wait_for(lambda: "accepting connections" in docker("exec", db, "pg_isready", "-U", "tomato",
                                                             "-h", "127.0.0.1", check=False), "PostgreSQL")
            wait_for(lambda: "Ping succeeded" in docker("exec", "--user", "rabbitmq", broker,
                                                       "rabbitmq-diagnostics", "ping", check=False), "RabbitMQ")
            settings.update(DATABASE_URL="jdbc:postgresql://db:5432/tomato", DB_PASSWORD=password,
                            REDIS_URL="redis://cache:6379", RABBITMQ_URL="amqp://tomato:" + broker_password + "@broker:5672")
        port = "8080" if kind == "api" else "10000"
        if kind == "bundled":
            # Capture the JVM's own mapping result without logging request data.
            settings["JAVA_TOOL_OPTIONS"] = "-Xlog:cds=info:file=/tmp/verification-cds.log"
        started = time.monotonic()
        backend = start("backend", image_id, settings, "-p", "127.0.0.1::" + port)
        if docker("inspect", "--format", "{{.Image}}", backend) != image_id:
            raise RuntimeError("Unexpected running image")
        if revision:
            actual = docker("inspect", "--format", '{{index .Config.Labels "org.opencontainers.image.revision"}}', backend)
            if actual != revision:
                raise RuntimeError("Unexpected image revision")
        address = docker("port", backend, port + "/tcp")
        if not address.startswith("127.0.0.1:"):
            raise RuntimeError("Expected a local published port")
        base = "http://" + address
        http = build_opener(ProxyHandler({}))

        def ready():
            if docker("inspect", "--format", "{{.State.Running}}", backend) != "true":
                raise RuntimeError("Backend stopped")
            with http.open(base + "/actuator/health/readiness", timeout=5) as response:
                return json.load(response)["status"] == "UP"

        wait_for(ready, kind)
        print(f"Container to readiness {kind} {time.monotonic() - started:.2f}s", flush=True)
        if kind == "bundled":
            cds = docker("exec", backend, "cat", "/tmp/verification-cds.log")
            if "/app/app.jsa" not in cds or "Mapped dynamic region" not in cds:
                raise RuntimeError("Bundled JVM did not map the trained application archive")
            print("PASS mapped application class archive", flush=True)
        with http.open(base + "/v3/api-docs", timeout=30) as response:
            paths = json.load(response)["paths"]
        if sum(len(item) for item in paths.values()) != 39:
            raise RuntimeError("Unexpected evaluation API operation count")
        subprocess.run([sys.executable, "-B", str(ROOT / "simulator/run.py"), "--url", base, "--verify-tracking"],
                       env={**os.environ, "NO_PROXY": "*", "no_proxy": "*",
                            "PAYMENT_WEBHOOK_SECRET": settings["PAYMENT_WEBHOOK_SECRET"]},
                       check=True, timeout=150)
        print(f"PASS {kind} readiness, OpenAPI, payment, dispatch, tracking and delivery")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("image", choices=("api", "bundled"))
    parser.add_argument("--image-ref")
    parser.add_argument("--revision")
    args = parser.parse_args()
    smoke(args.image, args.image_ref, args.revision)
