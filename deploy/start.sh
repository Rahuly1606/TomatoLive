#!/bin/bash
set -euo pipefail
cd "$(mktemp -d /tmp/tomato.XXXXXXXX)"
export HOME="$PWD"
: "${PAYMENT_WEBHOOK_SECRET:?Configure the evaluation webhook secret}"
export SERVER_PORT="${PORT:-10000}" SERVER_FORWARD_HEADERS_STRATEGY=framework
export DB_POOL_SIZE=6 DISPATCH_WORKERS=2
export JWT_SECRET="${JWT_SECRET:-$(openssl rand -base64 32)}"
export RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS="+S 1:1 +A 4 +SDcpu 1 +SDio 1"
export RABBITMQ_CONFIG_FILE="$PWD/rabbitmq.conf"
export RABBITMQ_MNESIA_BASE="$PWD/broker"
export RABBITMQ_LOGS=-
export ERL_EPMD_ADDRESS=127.0.0.1
export RABBITMQ_NODENAME=rabbit@localhost
export RABBITMQ_URL=amqp://127.0.0.1:5672
export REDIS_URL=redis://127.0.0.1:6379
umask 077
cat > rabbitmq.conf <<'EOF'
prometheus.tcp.ip = 127.0.0.1
listeners.tcp.1 = 127.0.0.1:5672
distribution.listener.interface = 127.0.0.1
vm_memory_high_watermark.absolute = 175MiB
disk_free_limit.absolute = 100MB
log.console.level = warning
EOF
ports=(6379 5672)
if [[ -n "${GROQ_API_KEY:-}" ]]; then
    echo 'Support configured for Groq'
elif [[ -n "${OPENAI_API_KEY:-}" ]]; then
    echo 'Support configured for OpenAI'
else
    echo 'Support using local order facts only'
fi
if [[ -z "${DATABASE_URL:-}" ]]; then
    echo 'Using temporary local PostgreSQL'
    export DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/postgres
    export DB_PASSWORD="${DB_PASSWORD:-$(openssl rand -hex 24)}"
    printf '%s\n' "$DB_PASSWORD" > dbpass
    initdb -D pg -U tomato --auth-local=trust --auth-host=scram-sha-256 --pwfile=dbpass --encoding=UTF8 --locale=C
    rm dbpass
    postgres -D pg -h 127.0.0.1 -k "$PWD" -c shared_buffers=8MB -c max_connections=16 -c work_mem=1MB &
    ports+=(5432)
else
    : "${DB_USER:?External database requires DB_USER}" "${DB_PASSWORD:?External database requires DB_PASSWORD}"
    [[ "$DATABASE_URL" == jdbc:postgresql://* ]] || { echo 'Expected JDBC PostgreSQL URL'; exit 1; }
    if [[ "$DATABASE_URL" == jdbc:postgresql://*.neon.tech/* && "$DATABASE_URL" == *sslmode=verify-full* && "$DATABASE_URL" != *sslrootcert=* && "$DATABASE_URL" != *sslfactory=* ]]; then
        export DATABASE_URL="${DATABASE_URL}&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"
    fi
    echo 'Using external PostgreSQL'
fi
redis-server --bind 127.0.0.1 --save "" --maxmemory 24mb &
rabbitmq-server &
for port in "${ports[@]}"; do
    for attempt in {1..100}; do
        if nc -z 127.0.0.1 "$port"; then break; fi
        sleep 1
    done
    nc -z 127.0.0.1 "$port" || exit 1
done
/opt/java/openjdk/bin/java -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 \
    -Xms48m -Xmx150m -Xss512k -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError -jar /app/app.jar &
wait -n
exit 1
