# Stage 1: Build the Spring Boot fat JAR
FROM maven:3.9.9-eclipse-temurin-23-alpine AS build
WORKDIR /app

# Cache Maven dependencies before copying source code
COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# Stage 2: Minimal Java 23 runtime image
FROM eclipse-temurin:23-jre-alpine
WORKDIR /app

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

# Cap JVM heap to 75% of container RAM to prevent OOM kills on 512MB cloud tiers
ENTRYPOINT ["java", \
  "-Xms64m", \
  "-Xmx224m", \
  "-XX:MaxMetaspaceSize=128m", \
  "-XX:ReservedCodeCacheSize=40m", \
  "-XX:MaxDirectMemorySize=32m", \
  "-Xss256k", \
  "-XX:+UseSerialGC", \
  "-XX:TieredStopAtLevel=1", \
  "-jar", "app.jar"]
