# DocuMind

DocuMind 是支持快速回答和智能推理的知识库问答系统。回答可通过引用回查原文，管理员可按知识库设置[无依据时的回答策略](docs/02-architecture/11-evidence-policy.md)。

## 本地启动

首次使用请先完成[部署与构建](deploy/README.md)。已有本机环境时，在项目根目录运行以下命令。

```sh
./deploy/manage.py start
./deploy/manage.py status
```

普通用户进入[问答工作区](http://127.0.0.1:5181/chat)，管理员进入[管理中心](http://127.0.0.1:5181/admin)。

## 项目文档

[架构总览](docs/02-architecture/01-overview.md) · [后端设计](docs/02-architecture/02-backend-design.md) · [文档解析](backend/docreader/README.md) · [前端开发](frontend/README.md) · [项目图解](docs/diagrams/README.md) · [DM200 测评](evaluation/README.md)
