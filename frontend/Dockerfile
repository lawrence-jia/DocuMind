ARG NGINX_IMAGE=nginx:alpine@sha256:785835ea65db4bba6f021acc0f3be91b0fef76a53fe41f8588c6698d2aed0606
FROM ${NGINX_IMAGE}
ENV BACKEND_UPSTREAM=http://host.docker.internal:9090

# 拷贝静态资源构建产物到 Nginx 默认目录
COPY dist /usr/share/nginx/html

# 拷贝自定义 Nginx 配置文件
COPY nginx.conf /etc/nginx/templates/default.conf.template

# 暴露容器内部 80 端口
EXPOSE 80

# 启动 Nginx
CMD ["nginx", "-g", "daemon off;"]
