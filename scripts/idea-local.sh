#!/bin/bash
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
case "${1:-}" in
  backend)
    shift
    config="$HOME/.config/voicemind"
    set -a
    for file in idea-local.env ai.env baidu-nlp.env oss.env; do
      source "$config/$file"
    done
    set +a
    export DEEPSEEK_API_KEY="${DEEPSEEK_API_KEY:-${EAGLE_AI_API_KEY:-}}"
    export EAGLE_OFFICIAL_NLP_API_KEYS="${EAGLE_OFFICIAL_NLP_API_KEYS:-${EAGLE_NLP_BAIDU_API_KEY:-}}"
    java_home="$(/usr/libexec/java_home -v 17)"
    cd "$root/backend"
    # ① 运行独立快照，IDEA/Maven 再次构建时不会覆盖正在读取的程序包。
    runtime_dir="$(mktemp -d "${TMPDIR:-/tmp}/voicemind-backend.XXXXXX")"
    cp target/eagle-mvp-1.0.0.jar "$runtime_dir/eagle-mvp-1.0.0.jar"
    exec "$java_home/bin/java" -jar "$runtime_dir/eagle-mvp-1.0.0.jar" "$@"
    ;;
  frontend)
    cd "$root/frontend"
    export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
    exec npm run dev -- --host 127.0.0.1
    ;;
  *) printf '用法：bash scripts/idea-local.sh backend|frontend\n' >&2; exit 2 ;;
esac
