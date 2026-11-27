#!/bin/bash

set -e

if [ -f "./dev/compose-local.yml" ]; then
   EXTRA_ARGS=(-f "./dev/compose-local.yml")
fi

if ${SEEDED:-false}; then
  echo "Using seeded database"
  EXTRA_ARGS+=(-f "./dev/compose-seeded.yml")
fi

docker compose -f ./dev/compose.yml "${EXTRA_ARGS[@]}" up -d

# Set up the logging
mkdir -p ./dev/logs
for service in frc-codex-lambda frc-codex-processor frc-codex-server frc-codex-support; do
  docker compose -f ./dev/compose.yml logs -f $service > ./dev/logs/$service.log 2>&1 &
done

echo "Waiting for healthy services..."
# Use 'docker compose ps' scoped to this project rather than bare 'docker ps',
# which queries *all* containers on the host. Any host container without a
# healthcheck will never reach the '(healthy)' state, causing an infinite wait
# that blocks startup even when all frc-codex services are ready.
until [ -z "$(docker compose -f ./dev/compose.yml ps --format '{{.Name}}: {{.Status}}' | grep -v '(healthy)')" ]; do
  if docker compose -f ./dev/compose.yml ps --format '{{.Name}}: {{.Status}}' | grep '(unhealthy)'; then
      echo "Some services are unhealthy, exiting..."
      exit 1
  fi
  echo "Some services are not ready, waiting..."
  sleep 1
  docker compose -f ./dev/compose.yml ps --format '  - {{.Name}}: {{.Status}}'
done
echo "All services are healthy!"
