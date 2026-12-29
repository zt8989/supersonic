FROM eclipse-temurin:17-jdk as base

# Set the working directory in the container
WORKDIR /usr/src/app

# Argument to pass in the supersonic version at build time
ARG SUPERSONIC_VERSION

# Copy the supersonic standalone zip file into the container
COPY assembly/build/supersonic-standalone-${SUPERSONIC_VERSION}.zip .

# Unzip the supersonic standalone zip (temurin images ship jar but not unzip);
# drop the bundled webapp because the frontend is served by its own nginx image
RUN jar xf supersonic-standalone-${SUPERSONIC_VERSION}.zip && \
    rm supersonic-standalone-${SUPERSONIC_VERSION}.zip && \
    rm -rf supersonic-standalone-${SUPERSONIC_VERSION}/webapp

FROM eclipse-temurin:17-jre

# Set the working directory in the container
WORKDIR /usr/src/app

# Argument to pass in the supersonic version at build time
ARG SUPERSONIC_VERSION

# OCI traceability args must be re-declared to cross the stage boundary
ARG GIT_COMMIT
ARG BUILD_DATE

# OCI labels: image can be traced back to the exact source commit, e.g.
#   podman inspect --format '{{index .Labels "org.opencontainers.image.revision"}}' supersonicbi/supersonic:<tag>
LABEL org.opencontainers.image.title="supersonic" \
      org.opencontainers.image.source="https://github.com/tencentmusic/supersonic" \
      org.opencontainers.image.revision=${GIT_COMMIT} \
      org.opencontainers.image.created=${BUILD_DATE}

# Copy the supersonic standalone folder into the container
COPY --from=base /usr/src/app/supersonic-standalone-${SUPERSONIC_VERSION} ./supersonic-standalone-${SUPERSONIC_VERSION}

# Create a symbolic link to the supersonic installation directory
RUN ln -s /usr/src/app/supersonic-standalone-${SUPERSONIC_VERSION} /usr/src/app/supersonic-standalone-latest

# Set the working directory to the supersonic installation directory
WORKDIR /usr/src/app/supersonic-standalone-${SUPERSONIC_VERSION}

# Expose the default port
EXPOSE 9080
# Command to run the supersonic daemon
RUN chmod +x bin/supersonic-daemon.sh
CMD ["bash", "-c", "bin/supersonic-daemon.sh restart standalone ${S2_DB_TYPE} && tail -f /dev/null"]
