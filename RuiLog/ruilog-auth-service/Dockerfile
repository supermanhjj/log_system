# 构建阶段：Maven + JDK17（构建全部在容器内完成，宿主机只需 Docker）
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

COPY settings.xml /root/.m2/settings.xml

COPY gsjdbc4.jar /tmp/gsjdbc4.jar
RUN mvn -q -B install:install-file \
      -Dfile=/tmp/gsjdbc4.jar \
      -DgroupId=com.huawei.gaussdb \
      -DartifactId=gsjdbc4 \
      -Dversion=1.0.0 \
      -Dpackaging=jar

COPY pom.xml /src/pom.xml
COPY ruilog-common/pom.xml /src/ruilog-common/pom.xml
COPY ruilog-auth-service/pom.xml /src/ruilog-auth-service/pom.xml
COPY ruilog-system-service/pom.xml /src/ruilog-system-service/pom.xml
RUN mvn -B -q -f /src/pom.xml -pl ruilog-auth-service -am dependency:go-offline || true

COPY ruilog-common/src /src/ruilog-common/src
COPY ruilog-auth-service/src /src/ruilog-auth-service/src
RUN mvn -B -f /src/pom.xml -pl ruilog-auth-service -am -DskipTests package

# 运行阶段：两个驱动都不进 fat jar，按 DB_FLAVOR 选外挂目录
FROM docker.m.daocloud.io/library/eclipse-temurin:17-jre
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
WORKDIR /app
COPY --from=build /src/ruilog-auth-service/target/ruilog-auth-service.jar /app/app.jar
COPY --from=build /root/.m2/repository/org/postgresql/postgresql/*/postgresql-*.jar /app/ext/postgres/
COPY --from=build /root/.m2/repository/com/huawei/gaussdb/gsjdbc4/1.0.0/gsjdbc4-1.0.0.jar /app/ext/gaussdb/
EXPOSE 8000
ENTRYPOINT ["sh", "-c", "EXT=/app/ext/postgres; if [ \"$DB_FLAVOR\" = \"gaussdb\" ]; then EXT=/app/ext/gaussdb; fi; echo \"[ruilog] driver=$EXT\"; exec java -Dloader.path=$EXT $JAVA_OPTS -jar /app/app.jar"]
