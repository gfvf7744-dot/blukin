FROM eclipse-temurin:17-jdk-alpine
WORKDIR /app
COPY BlikinApp.java index.html ./
RUN javac BlikinApp.java
EXPOSE 8080
CMD ["java", "BlikinApp"]
