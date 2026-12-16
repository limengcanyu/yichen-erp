#!/usr/bin/env bash
# 易宸 ERP 一键部署脚本
#   ./deploy.sh build        构建镜像（不启动）
#   ./deploy.sh up           构建并后台启动，等健康后打印地址
#   ./deploy.sh down         停掉应用容器（保留数据卷）
#   ./deploy.sh ps           看容器与健康状态
#   ./deploy.sh logs [svc]   跟随日志（svc: app / web / postgres / redis）
#   ./deploy.sh reset-db     删生产数据卷重建（二次确认，Flyway 重新跑）
set -euo pipefail

cd "$(dirname "$0")"

COMPOSE_BASE="docker-compose.yml"
COMPOSE_PROD="docker-compose.prod.yml"
ENV_FILE=".env"
# 独立 compose 项目名：与开发栈（项目名 yichen-erp）分开，up/down 不会碰开发容器
PROJECT_NAME="yichen-erp-prod"
APP_URL="http://127.0.0.1:${ERP_WEB_PORT:-8080}"
API_URL="http://127.0.0.1:${ERP_HTTP_PORT:-18080}"

dc() {
  docker compose -p "$PROJECT_NAME" -f "$COMPOSE_BASE" -f "$COMPOSE_PROD" --env-file "$ENV_FILE" "$@"
}

ensure_env() {
  if [[ ! -f "$ENV_FILE" ]]; then
    cp .env.example "$ENV_FILE"
    echo "已从 .env.example 生成 .env"
    echo "请先改掉里面的密码与密钥（POSTGRES_PASSWORD / YICHEN_ERP_JWT_SECRET / YICHEN_OPENAPI_MASTER_SECRET），再重新执行。" >&2
    exit 1
  fi
  # 挡一下「照抄示例里的 change-me 就上线」
  if grep -q "change-me" "$ENV_FILE"; then
    echo "[warn] .env 里还有 change-me 占位值，生产环境请务必替换。" >&2
  fi
  # 导出给脚本自己用（端口可能被 .env 改过）
  set -a
  # shellcheck disable=SC1090
  source "$ENV_FILE"
  set +a
  APP_URL="http://127.0.0.1:${ERP_WEB_PORT:-8080}"
  API_URL="http://127.0.0.1:${ERP_HTTP_PORT:-18080}"
}

wait_healthy() {
  echo -n "等待后端就绪（$API_URL/actuator/health）"
  for i in $(seq 1 90); do
    if curl -fsS "$API_URL/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
      echo " —— UP（${i}0s 内）"
      return 0
    fi
    echo -n "."
    sleep 2
  done
  echo
  echo "[error] 后端 3 分钟内没起来，看日志：./deploy.sh logs app" >&2
  return 1
}

cmd="${1:-help}"
case "$cmd" in
  build)
    dc build
    ;;
  up)
    ensure_env
    dc up -d --build
    wait_healthy || { dc ps; exit 1; }
    dc ps
    cat <<EOF

部署完成：
  前端（浏览器）  $APP_URL
  后端 API        $API_URL/api/v1
  接口文档        $API_URL/doc.html
  健康检查        $API_URL/actuator/health
  默认账号        admin / admin123（登录后请立即改密码）
EOF
    ;;
  down)
    dc down
    echo "应用容器已停止，数据卷保留（要清库用 ./deploy.sh reset-db）"
    ;;
  ps)
    dc ps
    ;;
  logs)
    shift || true
    dc logs -f --tail=200 "$@"
    ;;
  reset-db)
    ensure_env
    echo "即将删除生产数据卷（pgdata-prod / redisdata-prod）并重建，数据不可恢复。"
    read -r -p "输入 RESET 确认: " ans
    [[ "$ans" == "RESET" ]] || { echo "已取消"; exit 1; }
    dc down -v
    dc up -d --build
    wait_healthy
    ;;
  *)
    sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
    ;;
esac
