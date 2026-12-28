FROM eclipse-temurin:25 AS build

WORKDIR /app
COPY . .
RUN ./mvnw package -Dmaven.test.skip=true && \
    mv target/nanopub-monitor.war /app/nanopub-monitor.war

FROM tomcat:11.0.30
COPY --from=build /app/nanopub-monitor.war /usr/local/tomcat/webapps/ROOT.war

# Exit when the Java heap is full, so that the restart policy starts the monitor again instead
# of leaving it running with dead threads. Not in JAVA_OPTS, which docker-compose.yml sets and
# thereby replaces. The released image gets the same from the jib configuration in pom.xml.
ENV JAVA_TOOL_OPTIONS="-XX:+ExitOnOutOfMemoryError"

EXPOSE 8080