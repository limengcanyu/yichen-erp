# syntax=docker/dockerfile:1
# 易宸 ERP 前端镜像：node 编译 dist → nginx 托管并反代 /api
FROM node:22-alpine AS build
WORKDIR /app

# 国内走 npmmirror，容器里没有宿主 npm 配置
RUN npm config set registry https://registry.npmmirror.com

# 1) 依赖层（可缓存）
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci

# 2) 源码编译
COPY . .
RUN npm run build

FROM nginx:alpine
COPY --from=build /app/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 80
