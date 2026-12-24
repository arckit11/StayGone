FROM eclipse-temurin:21-jre-alpine
COPY server/target/server.jar /server.jar
USER 10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "/server.jar"]
