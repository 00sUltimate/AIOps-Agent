# JDK 버전은 pom.xml 의 java.version 과 여기 한 곳만 맞추면 된다.
ARG JAVA_VERSION=27

FROM eclipse-temurin:${JAVA_VERSION}-jdk AS build
WORKDIR /workspace
# pom 과 wrapper 만 먼저 복사해 의존성 레이어를 캐시한다.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN ./mvnw -B dependency:go-offline
COPY src src
RUN ./mvnw -B -DskipTests package \
    && java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination /workspace/extracted

FROM eclipse-temurin:${JAVA_VERSION}-jre
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./
USER app
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
