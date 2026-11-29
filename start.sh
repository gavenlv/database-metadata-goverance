#!/usr/bin/env bash
#
# Start the ClickHouse metrics dashboard from Git Bash.
# Usage: ./start.sh [extra maven spring-boot:run arguments]
#
set -euo pipefail

cd "$(dirname "$0")"

# Resolve a JDK 25 installation when JAVA_HOME is not already usable.
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  for candidate in \
    "/c/sandbox/tools/jdk/jdk-25.0.5.1+2" \
    "/c/Program Files/Eclipse Adoptium"/jdk-25* \
    "/c/Program Files/Java"/jdk-25*; do
    if [ -x "$candidate/bin/java" ]; then
      export JAVA_HOME="$candidate"
      break
    fi
  done
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "ERROR: JAVA_HOME is not set and no JDK 25 installation was found." >&2
  exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

# Resolve Maven when it is not on PATH.
MVN="mvn"
if ! command -v mvn >/dev/null 2>&1; then
  if [ -x "/c/sandbox/tools/apache-maven-3.9.9/bin/mvn" ]; then
    MVN="/c/sandbox/tools/apache-maven-3.9.9/bin/mvn"
  else
    echo "ERROR: Maven (mvn) was not found on PATH." >&2
    exit 1
  fi
fi

echo "JAVA_HOME: $JAVA_HOME"
echo "Starting dashboard on http://localhost:8080 (Ctrl+C to stop) ..."
exec "$MVN" spring-boot:run "$@"
