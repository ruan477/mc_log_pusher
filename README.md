# MC Pusher

KiraAI 插件 **mc_owner_monitor** 的配套服务端模组。

原来的做法是插件在服务端那台机器上逐行 tail `latest.log`，慢、而且日志格式一换就全瞎。
这个模组反过来：**服务器一侧主动把事件推出来**，一有卡顿、掉 TPS、玩家进出，立刻 POST 到插件的本地端口。

配合插件仓库：<https://github.com/ruan477/mc_owner_monitor>

## 它推什么

| 事件 | 触发时机 |
| --- | --- |
| `tick_lag` | 最近 100 tick 滚动平均超过阈值（默认 2000ms），带平均与峰值 |
| `heartbeat` | 每 `heartbeat_seconds` 一次；心跳断了说明服务端进程已经没了 |
| `join` / `leave` | 玩家进出 |
| `server` | 开服、备份开始、备份结束等生命周期 |

插件那头收到后按优先级聚合成限量快照塞进 LLM 上下文，`tick_lag` 这类严重故障还会走冷却告警，不刷屏。

## 环境要求

- Minecraft **1.21.11**（Fabric）
- Fabric Loader **>= 0.19.0**
- Fabric API
- Java **21**
- 服务端侧（`environment: server`，客户端不需要装）

## 安装

1. 把 release 里的 `mc-pusher-x.y.z.jar` 丢进服务端的 `mods/`
2. 确认插件那侧已经启用监听（默认 `http://127.0.0.1:25599/event`）
3. 重启服务端，首次启动会在 `config/mc-pusher.json` 生成配置

## 配置 `config/mc-pusher.json`

```json
{
  "enabled": true,
  "endpoint": "http://127.0.0.1:25599/event",
  "tick_threshold_ms": 2000.0,
  "spike_multiplier": 1.0,
  "cooldown_seconds": 30,
  "heartbeat_seconds": 5,
  "timeout_ms": 800
}
```

- `endpoint` 只走回环地址，**不要把它暴露到公网**
- `tick_threshold_ms` 是最近 100 tick 的滚动平均，50ms 才是 20 TPS 的满速，超过 2000ms 基本已经玩不动了
- `spike_multiplier` 单 tick 比阈值再差这么多倍就额外报一次尖峰
- `cooldown_seconds` 两次 `tick_lag` 推送之间的最小间隔
- `heartbeat_seconds` 设为 0 可关掉心跳
- `timeout_ms` 是 HTTP 连接/响应预算，**故意给得短**：插件没起也不能拖累主线程
- 配置改动需要重启生效

## 设计上的几个取舍

- **推送失败绝不抛异常**，网络出问题不能连累服务器 tick
- HTTP 调用短超时 + 独立线程，主线程只做投递不做等待
- 配置读坏了退回默认值，宁可不推也不能让服务器起不来
- 事件带服务器自增序号，插件侧靠它判断有没有漏

## 构建

```bash
./gradlew build
```

产物在 `build/libs/`。开发环境跑 `./gradlew runServer`。

## 许可

MIT
