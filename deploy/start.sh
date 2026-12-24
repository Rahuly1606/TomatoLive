#!/bin/bash
set -euo pipefail
cd "$(mktemp -d /tmp/tomato.XXXXXXXX)"
export HOME="$PWD"
: "${PAYMENT_WEBHOOK_SECRET:?Configure the evaluation webhook secret}"
export SERVER_PORT="${PORT:-10000}" SERVER_FORWARD_HEADERS_STRATEGY="${SERVER_FORWARD_HEADERS_STRATEGY:-none}"
export DISPATCH_WORKERS="${DISPATCH_WORKERS:-6}"
if [[ -z "${DATABASE_URL:-}" ]]; then
    # PostgreSQL has 16 connections, including three reserved slots.
    export DB_POOL_SIZE="${DB_POOL_SIZE:-10}"
    [[ "$DB_POOL_SIZE" =~ ^([1-9]|10)$ ]] || { echo 'Bundled DB_POOL_SIZE must be 1-10'; exit 1; }
else
    export DB_POOL_SIZE="${DB_POOL_SIZE:-20}"
    [[ "$DB_POOL_SIZE" =~ ^[1-9][0-9]*$ ]] || { echo 'Expected a positive DB_POOL_SIZE'; exit 1; }
fi
export SPRING_RABBITMQ_LISTENER_SIMPLE_PREFETCH=2
export SPRING_DATA_REDIS_TIMEOUT=3s
export JWT_SECRET="${JWT_SECRET:-$(openssl rand -base64 32)}"
# Let idle broker schedulers sleep on the shared CPU.
export RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS="+S 1:1 +A 4 +SDcpu 1 +SDio 1 +sbwt none +sbwtdcpu none +sbwtdio none"
export RABBITMQ_CONFIG_FILE="$PWD/rabbitmq.conf"
export RABBITMQ_MNESIA_BASE="$PWD/broker"
export RABBITMQ_LOGS=-
export ERL_EPMD_ADDRESS=127.0.0.1
export RABBITMQ_NODENAME=rabbit@localhost
umask 077
# Only start local listeners for dependencies without a managed URL.
private_ip=127.0.0.2
ports=()
if [[ "${1:-}" == --train ]]; then
    # Rootless builders may keep waiting for inherited output pipes after Java exits.
    stop_training_services() {
        local pid
        for pid in $(jobs -pr); do
            kill -TERM "$pid" 2>/dev/null || true
        done
        wait
        epmd -kill >/dev/null 2>&1 || true
    }
    trap stop_training_services EXIT
fi
if [[ -z "${REDIS_URL:-}" ]]; then
    redis_password=$(openssl rand -hex 32)
    cat > redis.conf <<EOF
bind $private_ip
protected-mode yes
requirepass $redis_password
save ""
maxmemory 24mb
EOF
    redis-server "$PWD/redis.conf" &
    ports+=(6379)
    export REDIS_URL="redis://:$redis_password@$private_ip:6379"
else
    echo 'Using external Redis'
fi
if [[ -z "${RABBITMQ_URL:-}" ]]; then
    broker_password=$(openssl rand -hex 32)
    cat > rabbitmq.conf <<EOF
prometheus.tcp.ip = 127.0.0.1
listeners.tcp.1 = $private_ip:5672
default_user = tomato
default_pass = $broker_password
cluster_formation.classic_config.nodes.1 = $RABBITMQ_NODENAME
distribution.listener.interface = 127.0.0.1
vm_memory_high_watermark.absolute = 175MiB
disk_free_limit.absolute = 100MB
log.console.level = warning
EOF
    rabbitmq-server &
    ports+=(5672)
    export RABBITMQ_URL="amqp://tomato:$broker_password@$private_ip:5672"
else
    echo 'Using external RabbitMQ'
fi
if [[ -n "${GROQ_API_KEY:-}" ]]; then
    echo 'Support configured for Groq'
elif [[ -n "${OPENAI_API_KEY:-}" ]]; then
    echo 'Support configured for OpenAI'
else
    echo 'Support using local order facts only'
fi
if [[ -z "${DATABASE_URL:-}" ]]; then
    echo 'Using temporary local PostgreSQL'
    export DATABASE_URL="jdbc:postgresql://$private_ip:5432/postgres"
    export DB_PASSWORD="${DB_PASSWORD:-$(openssl rand -hex 24)}"
    printf '%s\n' "$DB_PASSWORD" > dbpass
    initdb -D pg -U tomato --auth-local=trust --auth-host=scram-sha-256 --pwfile=dbpass --encoding=UTF8 --locale=C
    rm dbpass
    postgres -D pg -h "$private_ip" -k "$PWD" -c shared_buffers=8MB -c max_connections=16 -c work_mem=1MB &
    ports+=(5432)
else
    : "${DB_USER:?External database requires DB_USER}" "${DB_PASSWORD:?External database requires DB_PASSWORD}"
    [[ "$DATABASE_URL" == jdbc:postgresql://* ]] || { echo 'Expected JDBC PostgreSQL URL'; exit 1; }
    if [[ "$DATABASE_URL" == jdbc:postgresql://*.neon.tech/* ]]; then
        export TOMATO_IDLE_ENABLED="${TOMATO_IDLE_ENABLED:-true}"
        if [[ "$TOMATO_IDLE_ENABLED" == true ]]; then
            export SPRING_DATASOURCE_HIKARI_MINIMUMIDLE="${SPRING_DATASOURCE_HIKARI_MINIMUMIDLE:-0}"
            export SPRING_DATASOURCE_HIKARI_IDLETIMEOUT="${SPRING_DATASOURCE_HIKARI_IDLETIMEOUT:-60000}"
            export SPRING_DATASOURCE_HIKARI_KEEPALIVETIME="${SPRING_DATASOURCE_HIKARI_KEEPALIVETIME:-0}"
        fi
    fi
    if [[ "$DATABASE_URL" == jdbc:postgresql://*.neon.tech/* && "$DATABASE_URL" == *sslmode=verify-full* && "$DATABASE_URL" != *sslrootcert=* && "$DATABASE_URL" != *sslfactory=* ]]; then
        export DATABASE_URL="${DATABASE_URL}&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"
    fi
    echo 'Using external PostgreSQL'
fi
for port in "${ports[@]}"; do
    for attempt in {1..100}; do
        if nc -z "$private_ip" "$port"; then break; fi
        sleep 1
    done
    nc -z "$private_ip" "$port" || exit 1
done
# Use the same extracted class path and VM layout for training and serving.
java_options=(-XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1
    -Xms48m -Xmx150m -Xss512k -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError)
jar=/app/tomato-live-1.0.0.jar
if [[ "${1:-}" == --train ]]; then
    /opt/java/openjdk/bin/java "${java_options[@]}" -Dspring.context.exit=onRefresh \
        -XX:ArchiveClassesAtExit=/tmp/tomato/app.jsa -jar "$jar"
    exit 0
fi
/opt/java/openjdk/bin/java "${java_options[@]}" -Xshare:auto -XX:SharedArchiveFile=/app/app.jsa -jar "$jar" &
wait -n
exit 1
