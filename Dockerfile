FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-alpine AS jre
FROM alpine:3.25
# Compose uses curl for readiness. Require the patched BusyBox package family.
RUN apk upgrade --no-cache \
    && apk add --no-cache curl ca-certificates tzdata libstdc++ fontconfig ttf-dejavu \
        'busybox>=1.38.0-r12' 'busybox-binsh>=1.38.0-r12' 'ssl_client>=1.38.0-r12'
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk LANG=C.UTF-8 PATH="/opt/java/openjdk/bin:${PATH}"
WORKDIR /app
COPY --from=build /build/target/tomato-live-1.0.0.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","app.jar"]
