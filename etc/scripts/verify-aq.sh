#!/bin/bash
#
# Copyright (c) 2026 Oracle and/or its affiliates.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

set -euo pipefail

# The full image includes the XML DB libraries used by the XMLType tests.
image='container-registry.oracle.com/database/free:23.26.3.0'
password="Aq1$(openssl rand -hex 12)"
container=$(docker run --detach --publish 127.0.0.1:1521:1521 \
    --env "ORACLE_PWD=${password}" --health-interval=10s "${image}")
trap 'docker rm --force --volumes "${container}" >/dev/null' EXIT

deadline=$((SECONDS + 300))
until [[ "$(docker inspect --format '{{.State.Health.Status}}' "${container}")" == healthy ]]; do
  if (( SECONDS >= deadline )); then
    echo "Oracle Database Free did not become healthy within five minutes" >&2
    exit 1
  fi
  sleep 5
done

reports=extensions/messaging/aq/tests/aq/target/failsafe-reports
suite=io.helidon.extensions.messaging.tests.aq.AqConnectorIT
rm -f "${reports}/${suite}"*.txt
mvn "$@" -Dcache.enabled=false -Daq.test.url=jdbc:oracle:thin:@127.0.0.1:1521/FREEPDB1 \
    -Daq.test.user=system "-Daq.test.password=${password}" -Daq.test.xml=true

if ! grep -Eh '^Tests run: [1-9][0-9]*, Failures: 0, Errors: 0, Skipped: 0,' "${reports}/${suite}"*.txt; then
  echo "Expected a successful AqConnectorIT report with live tests and zero skips" >&2
  exit 1
fi
