FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml deploy/google-maven.xml ./
# Maven Central answers 429 when many people behind one address download at once. Then use Google's copy of it.
RUN mvn -B -q -U dependency:go-offline || mvn -B -q -U -s google-maven.xml dependency:go-offline
COPY src src
RUN mvn -B -q package -DskipTests || mvn -B -q -U -s google-maven.xml package -DskipTests

FROM eclipse-temurin:21-jre
# The system packages with their newest fixes, and without a service manager that nobody starts here.
RUN apt-get update -q && apt-get upgrade -yq && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
WORKDIR /app
COPY --from=build /src/target/tomato-live.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-jar", "app.jar"]
