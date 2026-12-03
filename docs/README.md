# 文档索引

这个仓库的文档分三类：**部署运维**（怎么把服务跑起来）、**协议参考**（字段什么意思）、
**实现参考**（代码是怎么走的）。

## 部署运维

| 文档 | 面向谁 | 内容 |
| --- | --- | --- |
| **[deployment.md](deployment.md)** | 想自己部署一套的运维/管理员 | 从零部署：配置下发服务、HTTPS 反代、launchd/systemd 常驻、远程工作区、签发识别码、排障 |
| [../tools/config-server/README.md](../tools/config-server/README.md) | 维护配置下发服务的人 | 服务端接口清单、校验规则、限流与识别码有效期语义、launchd 运维细节 |

## 协议参考

| 文档 | 内容 |
| --- | --- |
| [remote-config.md](remote-config.md) | 下发协议的字段含义、合并规则（`locked` / `key`）、用户覆盖、识别码有效期、限流语义 |
| [remote-config.example.json](remote-config.example.json) | 一份完整的配置样例，可直接改成自己的 |

## 实现参考

| 文档 | 内容 |
| --- | --- |
| [references/chat-generation-pipeline.md](references/chat-generation-pipeline.md) | 从发送消息到 AI 回复完成的完整数据流与核心类 |
| [../terminal/README.md](../terminal/README.md) | 终端模拟器内核的来源、与 `terminal-view` aar 的兼容关系、本地改动清单 |
| [../AGENTS.md](../AGENTS.md) | 仓库约定：模块结构、设计语言、构建命令 |

## 一些容易搞混的地方

| 东西 | 在哪 | 说明 |
| --- | --- | --- |
| 配置下发地址 | `RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT` | 编译进 App，用户不用填 |
| 客户端内置 Web 服务地址 | App 设置页「Web服务器」（本分支入口已移除，见 [deployment.md](deployment.md#11-客户端内置-web-服务可选多端访问)） | Ktor，默认 8080，把聊天界面暴露给局域网 |
| 远程工作区地址 | 服务端管理页「SSH 工作区」 | SSH 目标机器，和配置下发服务可以同机 |
| 运行数据（配置、识别码、密码） | `.local/config/` | 不进 git，备份它 |
