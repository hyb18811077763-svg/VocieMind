#!/usr/bin/env bash
# Maven 启动包装器（规避 Git-Bash / MSYS 下 mvn shell 脚本的 classworlds 路径问题）
#
# 用法：
#   ./build.sh compile
#   ./build.sh test
#   ./build.sh package -DskipTests
#
# 依赖：
#   JDK 17  -> D:/java/jdk-17.0.12
#   Maven   -> F:/develop/apache-maven/apache-maven-3.9.16

set -euo pipefail

JAVA_HOME="${EAGLE_JAVA_HOME:-D:/java/jdk-17.0.12}"
MAVEN_HOME="${EAGLE_MAVEN_HOME:-F:/develop/apache-maven/apache-maven-3.9.16}"
MAVEN_REPO="${EAGLE_MAVEN_REPO:-F:/develop/apache-maven/apache-maven-3.9.16/repository}"
PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

CLASSWORLDS_JAR="$(ls "$MAVEN_HOME"/boot/plexus-classworlds-*.jar | head -1)"

JAVA="$JAVA_HOME/bin/java"
if [ ! -x "$JAVA" ]; then
  JAVA="java"
fi

echo ">> JAVA_HOME = $JAVA_HOME"
echo ">> MAVEN_HOME = $MAVEN_HOME"
echo ">> project    = $PROJECT_DIR"

exec "$JAVA" \
  -classpath "$CLASSWORLDS_JAR" \
  "-Dmaven.home=$MAVEN_HOME" \
  "-Dclassworlds.conf=$MAVEN_HOME/bin/m2.conf" \
  "-Dmaven.multiModuleProjectDirectory=$PROJECT_DIR" \
  "-Dmaven.repo.local=$MAVEN_REPO" \
  org.codehaus.plexus.classworlds.launcher.Launcher \
  "$@"
