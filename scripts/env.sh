# Source this file: . scripts/env.sh
# Points the Docker CLI and Testcontainers at the Colima VM socket.
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
export DOCKER_DEFAULT_PLATFORM=linux/arm64
