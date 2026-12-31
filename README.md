# 邮聊 MailNode

**用你自己的邮箱聊天，没有中心服务器。装上软件，你就是一个节点。**

邮聊是基于邮箱协议的开源聊天软件（安卓 / Windows / Linux）。它没有官方服务器：
每个人用自己的邮箱账号登录，消息优先在公网节点之间直连/中继投递，
兜底通过双方各自的邮箱（SMTP 发信 / IMAP 收信）存储转发，
界面是 Telegram / Messenger 风格的聊天对话。

## 它是怎么工作的（v1.1 公网节点）

发送时按通道优先级（默认 `udp,relay,node,mail`）依次尝试，气泡上会标明实际通道：

1. **公网直连（UDP 打洞）**：通过 STUN 拿到自己的公网 UDP 映射，经 presence
   交换候选地址，双方互发探针打洞，之后可靠 UDP（ACK/重传/分片）直连。
2. **公网中继（MQTT）**：连公共 MQTT broker（单集群，默认 HiveMQ / Mosquitto /
   Eclipse，可在设置里增删，也可填自建中继，见 `relay/`）。在线状态走 retained
   presence 主题，消息走收件人 inbox 主题（主题是邮箱的 SHA-256，不暴露邮箱），
   信封 EC 签名 + ECDH/AES-GCM 端到端加密，broker 看不到正文。
   中继只是可替换的管道，不是官方服务器。
3. **局域网节点直连**：内嵌 HTTP 节点（端口 `39210`）+ UDP 广播发现（`39211`），
   同一 Wi-Fi 下自动互联；也可手动添加对方 `IP:端口`。
   直连成功必须收到带消息 id 的回执，杜绝假成功。
4. **邮箱兜底**：SMTP 发真实邮件（带 `X-MailNode` 头），对方 IMAP 增量拉取。
   默认「同时发邮箱副本」开启：直连/中继成功也发一封邮箱副本防丢，按消息 id 去重。

对方离线时，邮件躺在对方邮箱里（中继 QoS1 也会排队），上线后自动收取。

## Sync 多设备同步

同一邮箱在手机 / Windows / Linux 登录，消息、联系人、已读状态、昵称/设置、
设备列表自动同步，两条路并行：

- **邮箱同步**：IMAP 文件夹 `MailNodeSync`（自动 CREATE，APPEND 同步记录邮件，
  增量拉取）；QQ 等限制建文件夹时自动回退为给自己发同步邮件到 INBOX。
- **中继同步**：MQTT sync 主题，用邮箱+授权码 PBKDF2 派生密钥 AES-GCM 加密。
- **节点反熵**：与联系人节点相遇时交换消息 id 清单，自动补齐缺失消息。

冲突策略：消息按 id 去重；联系人/昵称/设置/已读以最后修改为准（LWW）。

## 登录说明（重要）

没有官方服务器，所以**没有验证码登录**——验证码需要中心服务器来发。
登录方式是「你的邮箱 + 授权码/应用专用密码」，软件会真实连接你的邮箱
服务商验证 IMAP 收信和 SMTP 发信，验证通过才进入主界面。

| 邮箱 | 怎么开 |
|---|---|
| QQ / Foxmail | 电脑打开 mail.qq.com → 设置 → 账户 → 开启「IMAP/SMTP服务」→ 生成 **16 位授权码**填进来（不是 QQ 密码） |
| 163 / 126 / Yeah | 网页版 设置 → POP3/SMTP/IMAP → 开启服务，设置**客户端授权密码** |
| Gmail | 开启两步验证后，在 Google 账号里生成**应用专用密码** |
| Outlook / Hotmail | 若开启两步验证，生成**应用密码**；必要时在网页版开启 IMAP |
| Yahoo / iCloud | 在账号安全里生成**应用专用密码** |
| 其他域名 | 默认 `imap.<域名>` / `smtp.<域名>`，可在高级设置里手填服务器 |

授权码只保存在本机（混淆存储，**不是加密**），请使用可撤销的授权码，
不要把主密码填进来。

## 收不到消息怎么办（诊断）

v1.1 针对 QQ 邮箱等真实服务商做了专项修复：QQ 默认不依赖
`UID SEARCH HEADER`（其返回空结果会吞消息），改走 `UID SEARCH ALL` 增量 +
`HEADER.FIELDS` 过滤；同时检查垃圾箱文件夹；签名异常的邮件标记「未验证签名」
不再丢弃；SMTP/IMAP 端口自动回退（465↔587、993↔143）。

还收不到时：打开 **设置 → 诊断**：

- **连接诊断**：逐步检测 DNS、TCP、TLS、IMAP 登录、SELECT、SMTP AUTH、
  给自己发测试邮件并确认到达、中继连通、STUN 公网地址，每步有耗时与服务器原文。
- **收信专项**：各文件夹邮件数、两种 SEARCH 方式结果数、拉取/过滤原因。
- **双账号自测**：给自己另一个邮箱发测试消息，逐步显示通道、SMTP 接受、
  邮箱到达、IMAP 拉取结果。

把诊断结果截图/复制发给开发者即可定位。聊天列表顶部也会显示上次收信状态与错误。

## 下载与运行

到 [Releases](../../releases) 下载对应平台的包：

- **安卓**：`mailnode-v1.1.apk`，直接安装（Android 8.0+，可覆盖 v1.0）。
  非官方商店签名，安装时允许「未知来源」即可。
- **Windows**：`mailnode-windows-v1.1.zip`，解压后双击 `MailNode.bat`
  （或 `MailNode.vbs` 无黑窗启动）。自带 Java 运行时，无需安装 Java。
  数据保存在解压目录的 `data` 文件夹（便携）。局域网直连如被防火墙拦截，
  允许 Java 通过防火墙，或靠中继/邮箱兜底（不会丢消息）。
- **Linux**：`mailnode-linux-v1.1.tar.gz`，解压后运行 `./mailnode.sh`。
  自带 Java 运行时。数据保存在解压目录的 `data` 文件夹（便携）。

桌面版直接跑 jar 也可以（需要 Java 8+）：`java -jar mailnode.jar`，
此时数据保存在 `~/.mailnode/`（可用环境变量 `MAILNODE_HOME` 改位置）。

## 自建中继

`relay/` 目录有独立 Java 版 MQTT 中继服务端（零依赖），部署到自己的服务器后，
在设置 → 公网节点 → broker 列表里添加 `你的域名:1883:plain`（或 TLS 反代后
`你的域名:8883:tls`）即可。详见 [relay/README.md](relay/README.md)。

## 功能（v1.1）

- 公网节点：STUN + UDP 打洞直连、MQTT 中继（presence 在线状态、加密投递）、
  局域网发现/直连、手动节点、自建中继、通道优先级可配。
- Sync：多设备同步（邮箱文件夹 + 加密中继 + 节点反熵）、设备列表。
- 丰富设置：个人资料、账号服务器、公网节点、同步、通知后台、存储备份
  （导出/导入 JSON）、安全（公钥指纹/锁定重置）、诊断、关于/检查更新。
- 收发可靠性：端口回退、QQ 收信策略、垃圾箱检查、签名标记不丢弃、
  发件箱自动重试、失败详情、收信状态条。
- 签名防冒充：EC P-256 身份密钥，TOFU 锁定对方公钥；
  节点/中继消息严格验签，邮箱通道异常标记警告。

## 从源码构建

需要 JDK 17+；安卓还需要 Android SDK（build-tools + platform）。

```bash
bash scripts/test.sh            # 全部测试（假邮箱/MQTT/STUN/UDP/Sync/中继）
bash scripts/build-android.sh   # dist/mailnode-v1.1.apk
bash scripts/build-desktop.sh   # dist/mailnode.jar
bash scripts/package-linux.sh   # dist/mailnode-linux-v1.1.tar.gz
bash scripts/package-windows.sh /path/to/windows-jre  # dist/mailnode-windows-v1.1.zip
java -jar dist/mailnode.jar --selftest
```

协议细节见 [docs/PROTOCOL.md](docs/PROTOCOL.md)。MIT 协议开源。
