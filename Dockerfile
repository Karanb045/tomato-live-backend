FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /workspace/target/tomato-live-0.0.1-SNAPSHOT.jar app.jar
RUN useradd --system --uid 10001 --no-create-home appuser \
    && chown appuser:appuser /app/app.jar
USER 10001
ENTRYPOINT ["java","-jar","/app/app.jar"]
