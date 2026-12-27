FROM eclipse-temurin:17-jre

WORKDIR /app
ENV GRADER_DATA_DIR=/data
VOLUME /data

COPY target/ai-homework-grader.jar /app/app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
