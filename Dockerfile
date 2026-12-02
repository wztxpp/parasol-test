FROM node:22-bookworm-slim AS frontend-build
WORKDIR /app/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-21 AS backend-build
WORKDIR /app
COPY backend/pom.xml backend/pom.xml
COPY backend/src backend/src
COPY --from=frontend-build /app/frontend/dist frontend/dist
RUN mvn -B -ntp -f backend/pom.xml -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --system parasol && useradd --system --gid parasol parasol
COPY --from=backend-build /app/backend/target/parasol-test-0.1.0-SNAPSHOT.jar parasol.jar
USER parasol
EXPOSE 18083
ENTRYPOINT ["java", "-jar", "/app/parasol.jar"]
