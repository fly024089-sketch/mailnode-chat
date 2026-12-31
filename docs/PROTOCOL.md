# MailNode 协议说明（v1）

邮聊没有中心服务器。两个节点之间有两条投递通道，消息 ID 全局唯一（UUID），
接收方按 ID 去重，因此同一条消息走哪条通道都只显示一次。

## 1. 身份与签名

- 每个节点首次启动生成 EC P-256 密钥对（`secp256r1`），私钥保存在本机
  存储文件中，公钥（X.509 DER 的 Base64）在节点信息、发现广播、邮件头中公开。
- 每条消息的签名载荷（UTF-8）为：

  ```
  mailnode/1\n<id>\n<from 小写>\n<to 小写>\n<timestamp 毫秒>\n<body>
  ```

  签名算法 `SHA256withECDSA`，签名值 Base64。
- 验签策略（TOFU）：
  - 已记录发送者公钥：消息携带的公钥必须与记录一致且签名有效，否则拒绝。
  - 未记录：签名有效则接受并锁定该公钥；节点消息无签名直接拒绝。
  - 邮件通道若带签名同样按上规则验；无签名的 MailNode 邮件（旧客户端）
    可接受，因为能进入收件箱本身需要邮箱层面的投递。

## 2. 邮箱通道

### 发信（SMTP）

标准 SMTP：EHLO →（STARTTLS）→ AUTH LOGIN/PLAIN → MAIL/RCPT/DATA，
正文做 dot-stuffing。邮件格式：

```
From: =?UTF-8?B?...?= <alice@qq.com>
To: <bob@163.com>
Subject: =?UTF-8?B?[MailNode] ...?=
Date: Thu, 31 Dec 2026 07:44:36 +0000
Message-ID: <uuid@mailnode>
MIME-Version: 1.0
Content-Type: text/plain; charset=UTF-8
Content-Transfer-Encoding: base64
X-MailNode: 1
X-MailNode-Id: <uuid>
X-MailNode-Type: chat
X-MailNode-Timestamp: <毫秒>
X-MailNode-From-Nickname: =?UTF-8?B?...?=
X-MailNode-PubKey: <Base64，可折行>
X-MailNode-Signature: <Base64，可折行>

<base64 正文：消息原文 + "\n\n-- \n由邮聊 MailNode 发送…">
```

正文是可读纯文本，普通邮件客户端打开也能看懂；接收方剥掉尾部标记行。

### 收信（IMAP）

LOGIN → ID（部分服务商如网易要求）→ SELECT INBOX，然后：

1. 优先 `UID SEARCH HEADER X-MailNode "1"`，只下载 MailNode 邮件；
2. 服务端不支持 HEADER 搜索（BAD/NO）时回退 `UID SEARCH ALL` 取最近若干封过滤；
3. 按 UID 增量：本地保存 `lastUid`，只拉取大于它的邮件；
   首次同步只取最近 100 封（回退路径 50 封），避免拉全历史；
4. `UID FETCH <uid> (BODY.PEEK[])`，正确解析 literal、MIME 头折叠、
   encoded-word、base64/quoted-printable 正文、multipart 取 text/plain；
5. 只把 `X-MailNode: 1`（或主题 `[MailNode]` 前缀）的邮件显示为聊天消息，
   按 `X-MailNode-Id` 去重，自己发的跳过。

### 服务商预设

IMAP 一律 993 SSL；SMTP 465 SSL 或 587 STARTTLS（Gmail/Outlook/iCloud）。
未知域名默认 `imap.<域名>` / `smtp.<域名>`，可手填。完整表见
`core/.../ProviderPresets.java`。

## 3. 节点通道

每个客户端启动内嵌 HTTP 服务器（默认端口 **39210**）：

| 请求 | 响应 |
|---|---|
| `GET /health` | `{"ok":true,"app":"MailNode","version":"1.0"}` |
| `GET /info` | `{"app","version","email","nickname","publicKey","port"}` |
| `POST /message` | 接受 `200 {"ok":true}`；拒绝 `403 {"ok":false,"error":"…"}` |

`POST /message` 的 JSON：

```json
{
  "type": "message",
  "id": "<uuid>",
  "from": "alice@qq.com",
  "to": "bob@163.com",
  "nickname": "爱丽丝",
  "body": "你好",
  "timestamp": 1798703076183,
  "publicKey": "<Base64 X.509>",
  "signature": "<Base64 ECDSA>"
}
```

接收方校验：字段完整、收件人是自己、按第 1 节规则验签；重复 ID 视为成功
（幂等），不重复入库。

### 局域网发现（UDP 39211）

每 15 秒向局域网广播地址发送 UDP 包：

```json
{"type":"mailnode-announce","app":"MailNode","version":"1.0",
 "email":"alice@qq.com","nickname":"爱丽丝","publicKey":"…","port":39210}
```

收到广播即记录在线节点（60 秒无广播视为离线；手动添加的节点不超时）。

### 节点名片

`mailnode://<email>@<host>:<port>?key=<publicKey>`，用于手动交换节点地址。

## 4. 发送策略

1. 对方节点已知且在线（发现或手动添加）→ 3 秒超时尝试直连 `POST /message`；
2. 直连成功 → 状态「已发送（节点直连）」；
3. 无节点/直连失败 → SMTP 发邮件 → 状态「已发送（邮箱）」；
4. 两者都失败 → 状态「发送失败」，界面可重试（同一消息 ID 重发，接收方去重）。

跨公网直连受 NAT 限制（需端口转发/VPN/同一局域网），邮箱通道负责
存储转发兜底。

## 5. 本地存储

单文件 JSON（桌面 `~/.mailnode/mailnode.json` 或便携目录 `data/`；
安卓应用私有目录）：账号配置、联系人（含锁定公钥）、消息、已读状态、
`lastUid`、节点密钥对、设置。邮箱授权码以 XOR+Base64 **混淆**保存
（不是加密），退出登录清除。

---

# v1.1 增补：公网节点 / 中继 / Sync

## 通道与优先级

默认 `udp,relay,node,mail`，设置可改。气泡标明实际通道：
公网直连（udp）/ 中继（relay）/ 局域网节点（node）/ 邮箱（mail）。
「同时发邮箱副本」默认开：直连/中继成功后仍发邮箱副本，按消息 id 去重。

## MQTT 中继

自写 MQTT 3.1.1 客户端（零依赖）：CONNECT（cleanSession=false，retained
QoS1 last will）、PUBLISH QoS1+PUBACK、SUBSCRIBE、PINGREQ 心跳、
断线指数退避重连。TLS 8883 优先、明文 1883 回退；broker 列表可增删，
默认单集群公共 broker：`broker.hivemq.com`、`test.mosquitto.org`、
`mqtt.eclipseprojects.io`（不用 EMQX 公共 broker，其集群节点不互通）。

主题（`<h>` = 收件/本人邮箱小写的 SHA-256 hex，不暴露邮箱）：

- `mailnode/v1/presence/<h>`：retained 签名在线信息
  `{type:"presence", email, nickname, publicKey, device, platform,
  udp:"ip:port", lanHost, nodePort, ts, online, signature}`，
  签名覆盖除 signature 外的规范化字段；过期（onlineUntil）或遗嘱
  `online:false` 判定离线。公钥 TOFU 锁定，不一致只警告不覆盖。
- `mailnode/v1/inbox/<h>`：聊天/反熵信封，QoS1。
- `mailnode/v1/sync/<h>`：本人多设备同步，retained 加密批次。

## 信封（relay / udp / node 共用）

```json
{
  "type": "chat | sync-hello | sync-request | sync-messages",
  "id": "消息/信封 id",
  "from": "发件邮箱", "to": "收件邮箱", "ts": 1234567890,
  "publicKey": "发件人 EC 公钥 Base64",
  "enc": {"ephemeralPublicKey": "...", "iv": "...", "ciphertext": "..."},
  "payload": { "...": "未加密时的明文载荷（仅无对方公钥时）" },
  "signature": "ECDSA 签名"
}
```

- 已知对方公钥时载荷经 ECDH(P-256) + SHA-256 KDF + AES-256-GCM 加密
  （`enc`），broker/中继看不到正文；未知公钥先经 presence/邮箱握手获取，
  中继通道在拿到公钥前不发送明文。
- 签名覆盖 `type|id|from|to|ts|sha256(payload 或 ciphertext)` 规范串。
- 节点/中继/UDP 通道严格验签，失败拒绝；邮箱通道验签失败接受并标记
  「未验证签名」（部分邮箱服务商会改写正文）。
- 局域网 HTTP `POST /message`、`/sync` 成功响应必须回带
  `{"ok":true,"id":"<消息id>"}` 回执，发送端校验 id 一致才算直连成功。

## STUN 与 UDP 打洞

- RFC 5389 Binding 请求，从 UDP 直连 socket 本身发出（映射属于该 socket），
  解析 XOR-MAPPED-ADDRESS / MAPPED-ADDRESS。默认 STUN：
  `stun.l.google.com:19302`、`stun.cloudflare.com:3478`、
  `stun.miwifi.com:3478`、`stun1.l.google.com:19302`，设置可改。
- 候选地址经 presence 交换，双方互发探针（probe 包）打开 NAT 映射，
  之后可靠 UDP：包头 magic `MN` + 类型 + 消息键哈希 + 序号/总数，
  800 字节分片，ACK + 重传 + 组装。默认 UDP 端口 39212。
- 对称 NAT 等打洞失败时自动回退中继/邮箱，不丢消息。

## Sync 同步记录

记录类型：`message`、`contact`、`read`、`profile`、`settings`、`device`，
每条含 `rid`（去重）、`deviceId`、`ts`（LWW 时钟）。
两条传输路：

1. 邮箱：IMAP 文件夹 `MailNodeSync`（CREATE 若不存在，APPEND 同步邮件
   `X-MailNode-Sync: 1`，正文 Base64 JSON），独立 `lastSyncUid` +
   UIDVALIDITY 增量拉取；CREATE 受限（如 QQ）回退 SMTP 给自己发同步邮件，
   在 INBOX 收信时识别应用。
2. 中继：`mailnode/v1/sync/<h>` retained 批次，PBKDF2-HMAC-SHA256
   （邮箱+授权码，60000 次迭代）派生密钥 AES-GCM 加密。

反熵：与联系人节点相遇发送 `sync-hello`（会话消息 id 清单，上限 500），
对方以 `sync-request` 索要缺失、`sync-messages` 补发，同样走信封通道。

## 邮箱收发兼容（QQ 专项）

- SMTP EHLO 使用邮箱域名；465 SSL ↔ 587 STARTTLS 自动回退，
  AUTH LOGIN 两步挑战、AUTH PLAIN 回退；记住实际可用端点。
- IMAP 993 SSL ↔ 143 STARTTLS 回退；LOGIN 失败尝试 AUTHENTICATE PLAIN；
  登录后发 ID 命令；UIDVALIDITY 变化重置 lastUid。
- QQ/Foxmail 默认 `UID SEARCH ALL` 增量 + `HEADER.FIELDS` 预过滤
  `X-MailNode` 再拉全文，不依赖 `UID SEARCH HEADER`（QQ 可能返回 OK 空结果）；
  其他服务商 HEADER 搜索报错/为空时同样回退 ALL 策略复核。
- 收信同时检查 LIST 发现的垃圾箱文件夹（junk/spam/垃圾）。
- 自发/别名邮件按消息 id 去重，不无条件跳过 `from == myEmail`。
- 诊断页记录每步服务器原文，区分 SMTP 接受与实际投递到达。
