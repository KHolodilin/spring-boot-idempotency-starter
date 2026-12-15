#!/usr/bin/env bash
# Download every third-party artifact the CI matrix resolves, once.
# Later jobs restore this repository and run Maven offline.
set -euo pipefail

# go-offline resolves each direct dependency on its own, so a transitive
# version overridden by the Spring Boot BOM is never stored. AssertJ and
# Mockito declare byte-buddy and byte-buddy-agent; the build collects 1.18.15.
# A reactor test-compile collects that mediated tree. dependency:resolve cannot:
# it looks for sibling SNAPSHOT jars that are not installed yet. The core
# test-jar is produced in this same reactor build, which go-offline skips.
resolve() {
  bash .github/mvn-retry.sh mvn -B -ntp -DskipTests "$@" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:go-offline
  bash .github/mvn-retry.sh mvn -B -ntp -DskipTests "$@" test-compile
}

resolve
resolve -Pboot3-34
resolve -Pboot3-latest

# Palantir Java Format and Checkstyle 14 are plugin-runtime artifacts.
# go-offline does not fetch them. PMD resolves maven-fluido-skin only when
# its report runs, which every matrix `mvn install` does. jacoco.skip avoids
# the coverage gate, which cannot pass while tests are skipped.
bash .github/mvn-retry.sh mvn -B -ntp -DskipTests spotless:check checkstyle:check
bash .github/mvn-retry.sh mvn -B -ntp -DskipTests -Djacoco.skip=true verify

# Surefire and Failsafe resolve surefire-junit-platform and the matching
# junit-platform-launcher only when they execute. skipTests returns first.
# Boot 4, Boot 3.4, and Boot 3.5 each bring their own JUnit Platform.
bash .github/mvn-retry.sh mvn -B -ntp -pl idempotency-core test
# -am rebuilds idempotency-core, which has no test by this name.
bash .github/mvn-retry.sh mvn -B -ntp -pl idempotency-spring-boot-starter-boot3 -am \
  test -DskipITs -Pboot3-34 -Dtest=IdempotencyAutoConfigurationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
bash .github/mvn-retry.sh mvn -B -ntp -pl idempotency-spring-boot-starter-boot3 -am \
  test -DskipITs -Pboot3-latest -Dtest=IdempotencyAutoConfigurationTest \
  -Dsurefire.failIfNoSpecifiedTests=false

if [ -d "${HOME}/.m2/repository" ]; then
  find "${HOME}/.m2/repository" -name '*.lastUpdated' -delete
  find "${HOME}/.m2/repository" -name '*.part' -delete
fi
