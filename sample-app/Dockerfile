FROM eclipse-temurin:21-jre-alpine
COPY sample-app/target/sample-app.jar /app.jar
USER 10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "/app.jar"]
