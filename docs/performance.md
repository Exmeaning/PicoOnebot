# PicoOnebot 0.25 性能与升级说明

消息 ID 映射仍可从旧版 JSON 加载。首次完整保存后，定时保存会把变化写到同目录的 `.delta` 文件。累计变动超过 128 个不同 ID 时重新生成完整快照。两个文件通过快照标识配对，正常重启可续写。

备份时请同时保存主文件和增量文件。计划降级到 0.24 时，先在新版完成完整保存并确认增量已合并。直接降级时旧版只能读取主文件，可能找不到最近的消息映射，影响引用和撤回。

小型状态请求由单独的工作线程处理。WebSocket 发送和查询在等待内核回调时可释放动作线程。每条连接一次最多合并 16 个已排队的小帧，保持消息顺序和每帧掩码。群成员快照会在内存紧张时部分回收，重新查询期间可能暂时显示默认角色。

## 本地基准

使用相同的 JDK 17 和合成数据，在 0.24 原算法与本版代码之间交替运行三轮，取各轮结果中位数。[原始记录](./performance-runs.csv) 中 base 表示原算法，perf8 表示本版应用代码，时间单位为纳秒。收消息回放每批 256 条记录，群聊占四分之三，预热 80 批，再测 81 批。P50 和 P95 均按批次内每条记录的平均耗时计算。

| 项目 | 0.24 P50 | 0.25 P50 | 0.24 P95 | 0.25 P95 |
|---|---:|---:|---:|---:|
| 收消息回放 | 4.30 µs | 5.79 µs | 10.34 µs | 8.46 µs |
| 一万条映射序列化 | 35.18 ms | 1.90 ms | 38.66 ms | 3.76 ms |
| 首页缓存热读 | 150.05 µs | 7.33 µs | 249.31 µs | 8.51 µs |
| 混合 CQ 解析 | 5.37 µs | 5.52 µs | 7.82 µs | 7.28 µs |
| 4 MiB 反向 WS 帧编码 | 2.94 ms | 2.21 ms | 3.50 ms | 2.43 ms |

收消息回放每条临时分配从 8382 B 降至 3838 B，线程 CPU 时间从 4432 ns 增至 6002 ns。回放覆盖去重、转换、内存映射和事件构造，不含真实 QQ、网络和下游消费。序列化与帧编码使用内存输出流。结果仅描述这些路径，无法推算设备常驻内存、整机 CPU 或端到端响应。

准备好 Android SDK 和项目依赖后可执行以下命令。旧版对照需沿用同一测试类，并为原序列化和页面读取逻辑提取同签名的测试入口。

```bash
PICO_BENCH=1 ./gradlew :app:testDebugUnitTest --tests pico.onebot.HotPathBenchmark --rerun
PICO_BENCH=1 ./gradlew :app:testDebugUnitTest --tests pico.onebot.InboundReplayBenchmark --rerun
```

## 运行时诊断

`_pico_diagnostics` 中的 `performance` 汇总各阶段耗时，单位为微秒。每条事件连接的 `broadcast_peers.steady` 跳过前 30 秒。queue 从本连接入队计到出队，wake_to_dequeue 从发起唤醒计到出队，io 包括写入和刷新调用，total 从创建共享对象计到本地刷新完成。阶段可能有重叠，请勿相加。heap_history 最多保留 20 个堆分配样本，采样至少间隔 30 秒。

Linux cgroup v2 宿主机可运行 `python3 tools/sample_container.py --seconds 120 --interval 10` 和 `python3 tools/sample_qq_threads.py --interval 10 --windows 12`。CPU 以单核 100% 计。分享结果前请检查时间、线程名和运行负载等信息。
