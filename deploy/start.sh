#!/bin/bash
set -euo pipefail
cd "$(mktemp -d /tmp/tomato.XXXXXXXX)"
export HOME="$PWD"
: "${PAYMENT_WEBHOOK_SECRET:?Configure the evaluation webhook secret}"
export SERVER_PORT=8081 SERVER_ADDRESS=127.0.0.1 SERVER_FORWARD_HEADERS_STRATEGY=framework
export DB_POOL_SIZE=6 DISPATCH_WORKERS=2
export JWT_SECRET="${JWT_SECRET:-$(openssl rand -base64 32)}"
export RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS="+S 1:1 +A 4 +SDcpu 1 +SDio 1"
export RABBITMQ_CONFIG_FILE="$PWD/rabbitmq.conf"
export RABBITMQ_MNESIA_BASE="$PWD/broker"
export RABBITMQ_LOGS=-
export ERL_EPMD_ADDRESS=127.0.0.1
export RABBITMQ_NODENAME=rabbit@localhost
umask 077
# Give Render an HTTP listener before starting any private protocol listeners.
sed "s/PUBLIC_PORT/${PORT:-10000}/;s|STARTED_FILE|$PWD/java-started|" /app/nginx.conf > nginx.conf
nginx -e stderr -p "$PWD/" -c "$PWD/nginx.conf" -g 'daemon off;' &
proxy_pid=$!
for attempt in {1..50}; do
    kill -0 "$proxy_pid"
    if nc -z 127.0.0.1 "${PORT:-10000}"; then break; fi
    sleep 0.1
done
nc -z 127.0.0.1 "${PORT:-10000}"
private_ip=127.0.0.2
redis_password=$(openssl rand -hex 32)
broker_password=$(openssl rand -hex 32)
cat > redis.conf <<EOF
bind $private_ip
protected-mode yes
requirepass $redis_password
save ""
maxmemory 24mb
EOF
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
    if [[ "$DATABASE_URL" == jdbc:postgresql://*.neon.tech/* && "$DATABASE_URL" == *sslmode=verify-full* && "$DATABASE_URL" != *sslrootcert=* && "$DATABASE_URL" != *sslfactory=* ]]; then
        export DATABASE_URL="${DATABASE_URL}&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"
    fi
    echo 'Using external PostgreSQL'
fi
redis-server "$PWD/redis.conf" &
rabbitmq-server &
for port in "${ports[@]}"; do
    for attempt in {1..100}; do
        if nc -z "$private_ip" "$port"; then break; fi
        sleep 1
    done
    nc -z "$private_ip" "$port" || exit 1
done
export REDIS_URL="redis://:$redis_password@$private_ip:6379"
export RABBITMQ_URL="amqp://tomato:$broker_password@$private_ip:5672"
/opt/java/openjdk/bin/java -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 \
    -Xms48m -Xmx150m -Xss512k -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError -jar /app/app.jar &
java_pid=$!
until nc -z "$SERVER_ADDRESS" "$SERVER_PORT"; do
    kill -0 "$java_pid"
    sleep 1
done
touch java-started
wait -n
exit 1
