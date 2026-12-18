# syntax=docker/dockerfile:1

# Stage 1: Dependency cache + Maven fat JAR build
FROM maven:3.9.9-eclipse-temurin-21 AS builder
WORKDIR /workspace

COPY pom.xml ./
RUN mkdir -p /root/.m2 \
    && printf '<settings><mirrors><mirror><id>google-maven-central</id><mirrorOf>central</mirrorOf><url>https://maven-central.storage-download.googleapis.com/maven2</url></mirror></mirrors></settings>\n' > /root/.m2/settings.xml \
    && mvn dependency:go-offline -B

COPY src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Minimal non-root JRE runtime
FROM eclipse-temurin:21.0.13.1_2-jre-jammy AS runtime
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system ledgerguard \
    && useradd --system --gid ledgerguard --home-dir /app --shell /usr/sbin/nologin ledgerguard

COPY --from=builder --chown=ledgerguard:ledgerguard /workspace/target/*.jar /app/app.jar

USER ledgerguard

ENV SPRING_PROFILES_ACTIVE=cloud
ENV JAVA_OPTS="-XX:+UseContainerSupport -Xmx320m -Xms128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=192m -Djava.security.egd=file:/dev/./urandom"
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD curl -fsS "http://localhost:${PORT:-8080}/actuator/health" || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dserver.port=${PORT:-8080} -jar /app/app.jar"]
