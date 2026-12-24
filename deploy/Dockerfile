FROM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS jre
FROM rabbitmq:4-alpine@sha256:7238c0fb55d0f18f338b675113e8d09222a2bf9749cd3bccc74e88a8fae99151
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
