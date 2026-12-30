#!/usr/bin/env bash
# 在一次性容器里起后端测试需要的 MySQL / Redis / RabbitMQ,然后执行命令(默认 mvn verify),结束时删除容器。
# 用法:scripts/it.sh [命令 参数...]   例如 scripts/it.sh mvn -o verify
# 裸跑 mvn test / verify 时,测试上下文若指向默认端口(3306 / 6379 / 5672)会被 ExternalServiceGuard 拒绝启动。
# RabbitMQ 目前没有用例必须依赖;起它是因为 @RabbitListener 连不上会一直在日志里刷连接失败的 ERROR。
# 被 kill -9 时来不及清理,残留容器用 docker ps -a --filter name=springclaw-it- 找到后用 docker rm -f -v 删掉(不带 -v 会留下匿名卷)。
set -euo pipefail

cd "$(dirname "$0")/.."

MYSQL_IMAGE=${IT_MYSQL_IMAGE:-mysql:8.0}
REDIS_IMAGE=${IT_REDIS_IMAGE:-redis/redis-stack-server:latest}
RABBITMQ_IMAGE=${IT_RABBITMQ_IMAGE:-rabbitmq:3-management}
READY_TIMEOUT=${IT_READY_TIMEOUT:-120}

RUN_ID="springclaw-it-$(date +%s)-$$"
MYSQL_CONTAINER="$RUN_ID-mysql"
REDIS_CONTAINER="$RUN_ID-redis"
RABBITMQ_CONTAINER="$RUN_ID-rabbitmq"

log() { printf '[it] %s\n' "$*"; }

die() {
  log "ERROR: $*" >&2
  exit 1
}

command -v docker >/dev/null 2>&1 || die "docker is required"
command -v openssl >/dev/null 2>&1 || die "openssl is required"

cleanup() {
  local status=$?
  trap - EXIT
  # -v:MySQL 和 RabbitMQ 镜像都声明了 VOLUME,不带它每次会留下一个匿名卷。
  for container in "$RABBITMQ_CONTAINER" "$REDIS_CONTAINER" "$MYSQL_CONTAINER"; do
    docker rm -f -v "$container" >/dev/null 2>&1 || true
  done
  if [ "$status" -eq 0 ]; then
    log "finished, containers removed"
  else
    log "exit status $status, containers removed; reports are under target/surefire-reports and target/failsafe-reports"
  fi
  exit "$status"
}

trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

published_port() {
  local published
  published=$(docker port "$1" "$2/tcp") || die "cannot find the published port of $1"
  printf '%s\n' "${published##*:}"
}

wait_until_ready() {
  local timeout=$1 container=$2 deadline
  shift 2
  deadline=$(( $(date +%s) + timeout ))
  until "$@" >/dev/null 2>&1; do
    if [ "$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null)" != "true" ]; then
      log "---- last lines of $container logs ----" >&2
      docker logs --tail 30 "$container" >&2 2>&1 || true
      die "$container exited before it was ready"
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      log "---- last lines of $container logs ----" >&2
      docker logs --tail 30 "$container" >&2 2>&1 || true
      die "$container is not ready after $timeout seconds"
    fi
    sleep 1
  done
  log "$container is ready"
}

export MYSQL_PASSWORD=$(openssl rand -hex 16)
export RABBITMQ_PASSWORD=$(openssl rand -hex 16)

log "starting disposable services ($RUN_ID)"

# 参数与 docker-compose.yml 保持一致:application.yml 的 JDBC URL 没有 allowPublicKeyRetrieval,
# 所以 MySQL 8 必须默认用 mysql_native_password。
# max-connections 要盖住整套测试:每个起 Spring 上下文的测试类各占一个 10 条连接的 Hikari 池(项目用默认值),
# 上下文被 Spring 缓存到 JVM 退出才释放,现在 7 个共 70 条;上限 50 时第 7 个上下文因 Too many connections 起不来。
docker run -d --name "$MYSQL_CONTAINER" \
  -p 127.0.0.1::3306 \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_PASSWORD" \
  -e MYSQL_DATABASE=springclaw \
  -e TZ=Asia/Shanghai \
  "$MYSQL_IMAGE" \
  --default-authentication-plugin=mysql_native_password \
  --character-set-server=utf8mb4 \
  --collation-server=utf8mb4_0900_ai_ci \
  --innodb-buffer-pool-size=128M \
  --max-connections=200 \
  --performance-schema=0 >/dev/null

# 不要覆盖 entrypoint / command,否则 Redis Stack 的 RediSearch 模块不会加载。
docker run -d --name "$REDIS_CONTAINER" \
  -p 127.0.0.1::6379 \
  -e REDIS_ARGS="--appendonly no --maxmemory 256mb --maxmemory-policy allkeys-lru" \
  "$REDIS_IMAGE" >/dev/null

# guest 只能从容器内登录,所以建一个专用账号。
docker run -d --name "$RABBITMQ_CONTAINER" \
  -p 127.0.0.1::5672 \
  -e RABBITMQ_DEFAULT_USER=springclaw_it \
  -e RABBITMQ_DEFAULT_PASS="$RABBITMQ_PASSWORD" \
  "$RABBITMQ_IMAGE" >/dev/null

MYSQL_PORT=$(published_port "$MYSQL_CONTAINER" 3306)
REDIS_PORT=$(published_port "$REDIS_CONTAINER" 6379)
RABBITMQ_PORT=$(published_port "$RABBITMQ_CONTAINER" 5672)

wait_until_ready "$READY_TIMEOUT" "$MYSQL_CONTAINER" \
  docker exec "$MYSQL_CONTAINER" \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping -h 127.0.0.1 -uroot --silent'
wait_until_ready 30 "$REDIS_CONTAINER" \
  docker exec "$REDIS_CONTAINER" redis-cli ping
# 不要用 rabbitmq-diagnostics 探测:docker exec 默认以 root 运行,它自己又是一个 Erlang 节点,
# 抢在服务端前面初始化 cookie 时会留下 root 属主的 .erlang.cookie,rabbitmq 用户读不了,服务端启动即崩。
wait_until_ready "$READY_TIMEOUT" "$RABBITMQ_CONTAINER" \
  docker exec "$RABBITMQ_CONTAINER" bash -c 'exec 3<>/dev/tcp/127.0.0.1/5672'

# 显式给全,避免继承 shell 里的同名变量。
export MYSQL_HOST=127.0.0.1 MYSQL_PORT="$MYSQL_PORT" MYSQL_DB=springclaw MYSQL_USER=root
export REDIS_HOST=127.0.0.1 REDIS_PORT="$REDIS_PORT" REDIS_PASSWORD= REDIS_DB=0
export SPRINGCLAW_REDISSON_ADDRESS="redis://127.0.0.1:$REDIS_PORT"
export RABBITMQ_HOST=127.0.0.1 RABBITMQ_PORT="$RABBITMQ_PORT" RABBITMQ_USERNAME=springclaw_it
export SPRINGCLAW_PRIMARY_API_KEY=test-key
export SPRINGCLAW_FEISHU_LONG_CONNECTION_ENABLED=false
export SPRINGCLAW_FEISHU_OUTBOUND_ENABLED=false

# Spring 把这些环境变量直接当属性用,优先级高于 application.yml 里的占位符,不能让它们把测试引到别处。
unset SPRING_DATASOURCE_URL SPRING_DATA_REDIS_URL SPRING_DATA_REDIS_HOST SPRING_DATA_REDIS_PORT \
  SPRING_RABBITMQ_HOST SPRING_RABBITMQ_PORT SPRING_RABBITMQ_ADDRESSES

if [ $# -eq 0 ]; then
  set -- mvn verify
fi

log "mysql=127.0.0.1:$MYSQL_PORT redis=127.0.0.1:$REDIS_PORT rabbitmq=127.0.0.1:$RABBITMQ_PORT"
log "running: $*"

# 命令放后台再 wait:这样命令运行期间 trap 也能执行,只给本脚本发的 TERM / INT / HUP 会转成 TERM 发给命令。
# 后台任务自己忽略 INT,所以不能原样转发。wait 被信号打断后会提前返回,所以要循环到命令真的退出。
# 循环以 wait 起头而不是先检查进程还在不在:命令若已退出并被回收,那样的检查会直接失败,退出状态就被吞成 0。
CHILD=
trap 'kill -TERM "$CHILD" 2>/dev/null || true' HUP INT TERM
"$@" <&0 &
CHILD=$!
STATUS=0
until wait "$CHILD"; do
  STATUS=$?
  kill -0 "$CHILD" 2>/dev/null || break
done
exit "$STATUS"
