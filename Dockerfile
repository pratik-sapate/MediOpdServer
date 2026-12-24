FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build

COPY pom.xml ./
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"
COPY --from=build /build/target/mediopd-api.jar ./mediopd-api.jar

EXPOSE 8000
ENTRYPOINT ["java", "-jar", "/app/mediopd-api.jar"]
