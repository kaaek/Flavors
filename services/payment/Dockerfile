# One image per service. Build from the REPOSITORY ROOT, because the service needs libs/:
#   docker build -f services/payment/Dockerfile -t flavors/payment:dev .

# --- Stage 1: build the shared libraries and the service ---------------------------------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY libs/ libs/
COPY services/campaign/src/main/java/ services/campaign/src/main/java/
COPY services/payment/.mvn/ services/payment/.mvn/
COPY services/payment/mvnw services/payment/pom.xml services/payment/
COPY services/payment/src/ services/payment/src/
# Tests run in CI (and need Docker), so they are skipped when building the image.
RUN libs/mvnw -B -q -f libs/pom.xml install -DskipTests \
 && services/payment/mvnw -B -q -f services/payment/pom.xml -Dmaven.test.skip=true -DskipCampaignTestFixtures package

# --- Stage 2: the image that actually runs -----------------------------------------------
FROM eclipse-temurin:25-jre
# Never run as root inside the container.
RUN useradd --system --no-create-home flavors
USER flavors
WORKDIR /app
COPY --from=build /build/services/payment/target/service.jar app.jar
# PORT, the PG* database variables, RABBITMQ_* and FLAVORS_JWKS_URI come from the environment.
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
