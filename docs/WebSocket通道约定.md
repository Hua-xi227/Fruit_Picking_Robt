# WebSocket 通道约定（务必遵守）

> 记录于 2026-11-22。起因：网页端订阅成功却收不到任何数据（定位/底盘/视频全无），
> 排查后确认是 nginx 把 `/ws-frontend` 改写到 `/ws/frontend` 导致落到了错误的处理器。

## 一、后端注册的端点

| 端点 | 处理器 | 用途 | 数据流向 |
|---|---|---|---|
| `/ws/location` | `LocationWebSocketHandler` | 设备上报（旧路径） | 小车 → 服务端 |
| `/ws-location` | `LocationWebSocketHandler` | **设备上报（当前前端使用）** | 小车 → 服务端 |
| **`/ws-frontend`** | **`LocationWebSocketHandler`** | **网页订阅（当前前端使用）** | 服务端广播 → 网页 |
| `/ws/frontend` | `FrontendWebSocketHandler` | 视频帧订阅 / 秒出图缓存 | 服务端推送 → 网页 |

### 关键点

`/ws-frontend` 和 `/ws-location` 注册在**同一个 handler 实例**上，因此共享同一个
`sessions` 集合：小车往 `/ws-location` 发的每一帧，都会广播给所有订阅了该 deviceId 的
`/ws-frontend` 连接。

而 `/ws/frontend`（`FrontendWebSocketHandler`）是**另一个实例、另一份会话表**，
它只接收调度器（`TelemetryPushScheduler`）的推送和视频帧，**不会转发小车的原始上报**。

## 二、nginx 规则（唯一正确写法）

```nginx
location /ws-frontend {
    proxy_pass http://fruitpicking-app:8082;   # ✅ 不要带 /ws/frontend
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_read_timeout 3600s;
}

location /ws-location {
    proxy_pass http://fruitpicking-app:8082;   # ✅ 同理，原样转发
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_read_timeout 3600s;
}
```

**禁止**写成 `proxy_pass http://fruitpicking-app:8082/ws/frontend;`
（会改写路径，落到 `FrontendWebSocketHandler`，网页从此收不到小车数据，
但 `subscribe` 仍然会回 `subscribed` 回执，极难排查）。

## 三、改 nginx.conf 的正确姿势

`/root/fruitpicking/nginx.conf` 是**单文件 bind mount**：

```bash
# 1) 备份
cp -a /root/fruitpicking/nginx.conf /root/fruitpicking/nginx.conf.bak.$(date +%Y%m%d_%H%M%S)

# 2) 修改（vi / sed 都行）

# 3) 校验 + 热重载
docker exec nginx nginx -t

# 4) ⚠️ 必须重启容器（单文件挂载改完 inode 变了，reload 读到的是旧文件）
docker restart nginx

# 5) 确认容器内看到的是新内容
docker exec nginx grep -A2 "location /ws-frontend" /etc/nginx/conf.d/default.conf
```

## 四、快速自检（30 秒）

```bash
# 端点是否被代理（400/426/101 = 通；404 = 没配）
curl -sk -o /dev/null -w "%{http_code}\n" https://HOST/ws-frontend
curl -sk -o /dev/null -w "%{http_code}\n" https://HOST/ws-location

# 绕过 nginx 直连后端对比（后端 8083 是明文 HTTP）
# ws://HOST:8083/ws-frontend   ← 能收到数据
# wss://HOST/ws-frontend       ← 收不到 → 说明 nginx 层的转发有问题
```

## 五、其他踩过的坑

1. **`application.yml` 被覆盖**：11/13 的提交整份覆盖了 `application.yml`，导致
   `/api/chassis/**`、`/api/arm-telemetry/**` 从 JWT 白名单里消失 → 所有相关接口 401。
   改配置类文件前先 `git pull`，改完确认白名单仍在。
2. **前端 dist 目录被重建**：bind mount 绑的是目录 inode，`rm -rf dist && mkdir dist`
   之后容器仍指向旧目录 → 线上永远是旧页面。必须 `docker restart nginx`。
3. **容器日志无上限**：`fruitpicking-app` 日志涨到 30GB 写满磁盘。
   已做：MyBatis 关闭 SQL 打印、日志级别降到 info、`/etc/cron.daily/docker-log-truncate`
   每天清理超 100MB 的容器日志。
