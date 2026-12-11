# 前端镜像：只把构建产物打进 nginx，网关配置由 k8s initContainer 运行期渲染。
# 构建上下文是【仓库根目录】（需要 frontend/dist）：
#   docker buildx build --platform linux/arm64 --load \
#     -f RuiLog/deploy/release/dockerfiles/web.Dockerfile \
#     -t ruilog-java/frontend:0.2.0-arm64 .
FROM nginx:1.27-alpine
COPY frontend/dist /usr/share/nginx/html
