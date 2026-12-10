#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MVN="${EAGLE_MAVEN:-mvn}"
if ! command -v "$MVN" >/dev/null 2>&1; then
 MVN='/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn'
fi
if [[ ! -x "$MVN" ]] && ! command -v "$MVN" >/dev/null 2>&1; then echo '未找到Maven，请安装或设置EAGLE_MAVEN';exit 1;fi
cd "$ROOT/frontend"
npm ci
npm run build
cd "$ROOT"
"$MVN" -B -pl backend -am package
