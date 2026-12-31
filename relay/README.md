# 自建中继（可选）

`MailNodeRelay.java` 是零依赖的独立 Java MQTT 3.1.1 中继服务端，
实现邮聊需要的子集：CONNECT、SUBSCRIBE、PUBLISH QoS0/1 + PUBACK、
retained 消息、last will、心跳、持久订阅、离线 QoS1 队列、主题通配符。

客户端与自建中继的对接就是标准 MQTT：设置 → 公网节点 → broker 列表
添加你的地址即可，无需改代码。中继只转发加密信封，看不到消息正文
（信封 ECDH+AES-GCM 端到端加密，presence/同步同样签名/加密）。

## 构建与运行

需要 JDK 8+：

```bash
javac -encoding UTF-8 MailNodeRelay.java
java MailNodeRelay 1883
```

systemd 示例：

```ini
[Unit]
Description=MailNode Relay
After=network.target

[Service]
WorkingDirectory=/opt/mailnode-relay
ExecStart=/usr/bin/java MailNodeRelay 1883
Restart=always

[Install]
WantedBy=multi-user.target
```

防火墙放行 TCP 1883。

## 客户端配置

- 明文：设置里添加 `你的域名:1883:plain`，并把它移到 broker 列表前面
  （新添加的默认排最前，客户端按顺序尝试）。
- TLS：用 stunnel / nginx stream / Caddy L4 把 8883 反代到本机 1883 并
  配置证书，然后添加 `你的域名:8883:tls`。公网部署强烈建议 TLS，
  否则 presence 元数据（昵称/公钥/候选地址）明文可见，正文仍加密。

## 说明

- 这是给个人/小圈子用的轻量中继：无账号认证（靠信封签名与加密保证安全），
  不要把它当作公开 MQTT broker 对外开放滥用。
- 也可以直接用现成的 MQTT broker（Mosquitto / HiveMQ / EMQX 自建等），
  客户端填同样的地址格式即可，协议完全兼容。
- 本地验证：`bash scripts/test.sh` 含 Python MQTT 客户端对本中继的
  订阅/发布/retained/遗嘱实测（真实 TCP）。
