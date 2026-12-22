FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine AS jre
FROM rabbitmq:4-alpine
RUN apk upgrade --no-cache \
    && apk add --no-cache postgresql17 postgresql17-client redis bash tini openssl nginx \
    && mkdir -p /app /tmp/tomato \
    && chown rabbitmq:rabbitmq /tmp/tomato
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=build /build/target/tomato-live-1.0.0.jar /app/app.jar
COPY deploy/start.sh /app/start.sh
COPY deploy/nginx.conf /app/nginx.conf
RUN sed -i 's/\r$//' /app/start.sh
USER rabbitmq
WORKDIR /tmp/tomato
EXPOSE 10000
ENTRYPOINT ["/sbin/tini","-g","--","/bin/bash","/app/start.sh"]
