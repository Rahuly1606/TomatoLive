FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine AS jre
FROM rabbitmq:4-alpine
RUN apk upgrade --no-cache \
    && apk add --no-cache 'busybox>=1.38.0-r12' 'busybox-binsh>=1.38.0-r12' 'ssl_client>=1.38.0-r12' \
        postgresql17 postgresql17-client redis bash tini openssl \
    && mkdir -p /app /tmp/tomato \
    && chown rabbitmq:rabbitmq /tmp/tomato
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=build /build/target/tomato-live-1.0.0.jar /app/app.jar
COPY deploy/start.sh /app/start.sh
RUN sed -i 's/\r$//' /app/start.sh
USER rabbitmq
WORKDIR /tmp/tomato
EXPOSE 10000
ENTRYPOINT ["/sbin/tini","-g","--","/bin/bash","/app/start.sh"]
