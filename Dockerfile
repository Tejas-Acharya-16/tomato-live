FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
# Maven Central answers 429 when many people behind one address download at once: wait and ask again.
RUN for i in 1 2 3; do mvn -B -q -U dependency:go-offline && break; sleep 20; done
COPY src src
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre
# The system packages with their newest fixes, and without a service manager that nobody starts here.
RUN apt-get update -q && apt-get upgrade -yq && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
WORKDIR /app
COPY --from=build /src/target/tomato-live.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-jar", "app.jar"]
