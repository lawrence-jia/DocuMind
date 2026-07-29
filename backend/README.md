# DocuMind Backend

Spring Boot 3.3.x 后端服务，基于 PostgreSQL + Redis 构建。

## 技术栈

- **框架**: Spring Boot 3.3.x
- **语言**: Java 17
- **ORM**: Spring Data JPA + Hibernate
- **数据库**: PostgreSQL
- **缓存**: Redis
- **安全**: Spring Security + JWT
- **AI**: Spring AI (OpenAI + Milvus + Neo4j)
- **消息队列**: Apache Kafka
- **对象存储**: MinIO
- **API 文档**: SpringDoc OpenAPI (Swagger)
- **构建**: Maven
- **代码生成**: MapStruct + Lombok

## 项目结构

```
backend/
├── src/
│   ├── main/
│   │   ├── java/com/documind/
│   │   │   ├── DocumindApplication.java
│   │   │   ├── config/          # 配置类
│   │   │   ├── controller/      # 控制器
│   │   │   ├── service/         # 业务逻辑
│   │   │   ├── repository/      # 数据访问
│   │   │   ├── entity/          # 实体类
│   │   │   ├── dto/             # 请求/响应 DTO
│   │   │   ├── common/          # 通用类（异常、响应等）
│   │   │   └── security/        # 安全相关
│   │   └── resources/
│   │       ├── application.yml
│   │       ├── application-local.yml
│   │       ├── application-dev.yml
│   │       └── application-prod.yml
│   └── test/
│       └── java/com/documind/
├── pom.xml
├── .gitignore
└── README.md
```

## 环境配置

### 环境变量

| 变量 | 描述 | 默认值 |
|------|------|--------|
| `SPRING_PROFILES_ACTIVE` | 激活的配置 | `local` |
| `SERVER_PORT` | 服务端口 | `8080` |
| `DB_USERNAME` | 数据库用户名 | `postgres` |
| `DB_PASSWORD` | 数据库密码 | `postgres` |
| `REDIS_HOST` | Redis 地址 | `localhost` |
| `REDIS_PORT` | Redis 端口 | `6379` |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka 地址 | `localhost:9092` |

### 配置文件

- `application.yml` - 公共配置
- `application-local.yml` - 本地开发环境
- `application-dev.yml` - 开发环境
- `application-prod.yml` - 生产环境

### 启动方式

```bash
# 本地开发（默认）
mvn spring-boot:run

# 指定环境
SPRING_PROFILES_ACTIVE=dev mvn spring-boot:run

# 打包
mvn clean package

# 运行 JAR
java -jar target/documind-backend-0.1.0.jar
```

## API 文档

启动后访问：
- Swagger UI: http://localhost:8080/swagger-ui.html
- OpenAPI JSON: http://localhost:8080/api-docs

## 下一步

1. 确认技术栈选择（MyBatis / Spring Security / Spring AI 等）
2. 设计数据库表结构
3. 实现核心模块（认证、知识库、文档等）
4. 集成 AI 能力
