FROM eclipse-temurin:21-jdk AS build
RUN --mount=type=bind,target=/project \
    --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml \
    --mount=type=cache,target=/root/.m2,sharing=locked \
    mkdir /src && cp -R /project/.mvn /project/mvnw /project/pom.xml /project/src /src/ \
    && cd /src && ./mvnw -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
COPY --from=build /src/target/library-0.0.1-SNAPSHOT.jar /app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app.jar"]
