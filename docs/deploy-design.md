# MES 一键部署设计（M13-C）

目标：一条命令把 MES 跑起来（PostgreSQL + Redis + 后端 + 前端），开发机与服务器同一套文件，不依赖手工 `java -jar`。ERP 侧同构方案见 `yichen-erp/docs/deploy-design.md`，本文只写 MES 的差异与取舍。

## 1. 现状查证（改造前）

- `docker-compose.yml` 只有 `postgres`(16-alpine) + `redis`，没有应用容器；没有 `Dockerfile`。
- 没有 `scripts/`，没有 `deploy.sh`；`docs/DEPLOYMENT.md` 讲的是手工 `java -jar` + `npm run dev`。
- CI 触发分支写 `[main, dev]`，而实际分支是 `master` → 从来没触发过。
- 三处与本机现状不一致：库版本 16 vs 18、卷挂 `/var/lib/postgresql/data`（PG18 官方镜像已改挂载点）、端口没绑 `127.0.0.1`。

## 2. 镜像与编排

### 2.1 后端镜像（`Dockerfile`）

多阶段：`maven:3.9-eclipse-temurin-17` 构建 → `eclipse-temurin:17-jre` 运行。

- **不做 `dependency:go-offline`**（实测卡住 10 分钟）：多模块互相引用 SNAPSHOT，它会去远端找 `yichen-mes-common:0.1.0-SNAPSHOT` 反复重试。改为一次拷全源码直接 `package`，依赖靠 `--mount=type=cache,target=/root/.m2` 跨构建复用。
- `.dockerignore` 排除 `.git`、`**/target`、`node_modules`、`docs/`、`*.md`、`.env`。
- `COPY docker/maven-settings.xml /root/.m2/settings.xml`：容器里没有本机的 `~/.m2/settings.xml`，直连中央仓库在国内会长时间卡住（首次构建实测停在 go-offline 数分钟），统一走阿里云镜像。
- 构建阶段 `-DskipTests`：测试要 Testcontainers，镜像构建里没有 Docker，不能跑。
- 运行阶段非 root（uid 10001）、`JAVA_OPTS` 默认 `-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8`。
- `HEALTHCHECK` 用 `/dev/tcp/127.0.0.1/18081` 探端口（MES 没有 actuator，避免为了探活引入新依赖）。

### 2.2 前端镜像（`yichen-mes-ui/Dockerfile`）

`node:22-alpine` 里先 `npm config set registry https://registry.npmmirror.com`，再 `npm ci` + `npm run build` → `nginx:alpine` 托管 `dist`。`nginx.conf`：`/api/` 反代 `http://app:18081`，`/assets/` 缓存 30 天，`try_files $uri $uri/ /index.html` 支持前端路由。

### 2.3 编排叠加（`docker-compose.yml` + `docker-compose.prod.yml`）

```
docker compose -f docker-compose.yml -f docker-compose.prod.yml --env-file .env up -d --build
```

| 服务 | 生产叠加层改动 | 端口（只绑 127.0.0.1） |
|---|---|---|
| postgres | 升 `postgres:18-alpine`，卷 `yichen-mes-pgdata-prod:/var/lib/postgresql` | `${MES_DB_PORT:-25433}` |
| redis | 端口映射 | `${MES_REDIS_PORT_HOST:-26380}` |
| app | 新增，`extra_hosts: host.docker.internal` | `${MES_HTTP_PORT:-18081}` |
| web | 新增 nginx 前端 | `${MES_WEB_PORT:-8081}` |

- **dev 的 `docker-compose.yml` 保持 16-alpine 与旧卷路径不动**：本机开发库里已有真机数据，升版本换挂载点等于丢数据。要升就单独做一次数据迁移，不在本次范围。
- 生产用独立卷 `yichen-mes-pgdata-prod`，`down` 不会动开发卷。
- **`ports` / `volumes` 必须写 `!override`**：compose 默认追加合并，不写就会同时带上 dev 的 `15433` 和旧卷路径。
- **容器名与项目名都要隔离**：叠加层改 `yichen-mes-postgres-prod` / `yichen-mes-redis-prod`，`deploy.sh` 里 `-p yichen-mes-prod`；否则 `up` 会把开发容器 `yichen-mes-postgres` 当成配置变更直接重建。
- `extra_hosts: host.docker.internal:host-gateway` 让容器能直连宿主上的 ERP（默认 `http://host.docker.internal:18080`）。ERP 在宿主、MES 在容器，是最省事的组合方式。

## 3. 配置外置

`application.yml` 只把两项改成环境变量（默认值＝原本地值，本地开发行为不变）：

| 变量 | 默认 |
|---|---|
| `YICHEN_MES_DB_URL` | `jdbc:postgresql://127.0.0.1:15433/yichen_mes` |
| `YICHEN_MES_DB_USER` / `YICHEN_MES_DB_PASSWORD` | `yichen` / `yichen` |

ERP 对接、管理员密码、JWT 密钥这些原本就支持 `${VAR:default}`，由 compose 注入。

`.env.example` 列出全部变量并标注 `change-me`；`.gitignore` 已加 `.env`。

## 4. `deploy.sh`

| 子命令 | 行为 |
|---|---|
| `build` | `dc build` |
| `up` | 检查 `.env`（没有则从 example 复制并退出；含 `change-me` 打 warn）→ `up -d --build` → 轮询 `/api/v1/health` 判 `"code":0`（90 次 × 2s）→ 打印地址与账号 |
| `down` | 停容器，保留数据卷 |
| `ps` / `logs [svc]` | 查状态 / 跟日志 |
| `reset-db` | 输入 `RESET` 二次确认 → `down -v` → 重新起（Flyway 重建表） |

## 5. CI

`.github/workflows/ci.yml` 触发分支改为 `master`。后端 job 仍 `-DskipTests`（CI 机器上没有 Docker 跑不了 Testcontainers），真实测试靠本地 `mvn test`。

## 6. 验收口径

1. `./deploy.sh up` 后 `curl 127.0.0.1:18081/api/v1/health` 返回 `code:0`。
2. 浏览器访问 `http://127.0.0.1:8081` 出登录页，用 `.env` 里的管理员密码登录成功。
3. 经前端 8081 的 `/api/v1/**` 能打通后端（Nginx 反代生效）。
4. `./deploy.sh down` 后再 `up`，数据仍在（生产卷没删）。
5. 开发容器（`yichen-postgres`、`yichen-mes-postgres`、`yc-redis`）全程不受影响。

## 7. 风险与未做

- 前端镜像在容器里全量 `npm ci`，首次构建要下依赖；后续加 `--mount=type=cache` 可加速。
- 没有做多副本/负载均衡，单机单实例定位。
- 没有 HTTPS：生产应在前面挂 Nginx/Caddy 反向代理并签证书，本方案只管到 80。
- 生产库默认口令在 `.env`，脚本只做占位检查，真正的密钥管理（KMS/Vault）不在范围内。

## 8. 后续可做（M13-D 候选，暂缓）

与 ERP+MES 合并部署同一件事，见 `yichen-erp/docs/deploy-design.md` §5：共享 `yichen-net`、MES 的 `YICHEN_MES_ERP_BASE_URL` 改指 `http://yichen-erp-app:18080`、顶层 `deploy-all.sh` 串起「起 ERP → 注册开放平台应用 → 生成 MES .env → 起 MES」。2026-12-16 决定暂缓，现状用 `host.docker.internal` + `.env` 手填 key/secret 即可。

