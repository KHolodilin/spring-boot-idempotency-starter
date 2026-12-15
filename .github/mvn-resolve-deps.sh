#!/usr/bin/env bash
# Download third-party artifacts once, into the local repository this job will cache.
# Later CI jobs restore that cache. They must not each ask Central for reactor-core.
set -euo pipefail

# go-offline skips reactor artifacts (the test-jar is built later by -am).
# Boot 3.4 and Boot 3.5 are separate profiles, so resolve them in this same job.
resolve() {
  bash .github/mvn-retry.sh mvn -B -ntp -DskipTests "$@" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:go-offline
}

resolve
resolve -Pboot3-34
resolve -Pboot3-latest

# Palantir Java Format and Checkstyle 14 are plugin-runtime artifacts.
# go-offline does not fetch them; one check invocation does. PMD's jars are
# already in the repository from go-offline.
bash .github/mvn-retry.sh mvn -B -ntp -DskipTests spotless:check checkstyle:check

if [ -d "${HOME}/.m2/repository" ]; then
  find "${HOME}/.m2/repository" -name '*.lastUpdated' -delete
  find "${HOME}/.m2/repository" -name '*.part' -delete
fi
