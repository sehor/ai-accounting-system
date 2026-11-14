# 常驻后端生命周期与监听线程累积修复

2026-11-14（Asia/Shanghai）。用户要求保留 8080，并明确普通测试不应逐条重启常驻后端。本问题独立于 R09-B 分页，R09-B 尚未实施。

## 原因与选择

- 原 JVM PID 26132 的两次线程快照有 25 个 `File Watcher`；CPU 增量最高的线程均位于 Spring Boot DevTools `FileSystemWatcher$Watcher.scan/run`。
- 本机 `spring-boot-devtools:4.1.0` 的 `FileWatchingFailureHandler.handle()` 字节码在 `latch.await()` 返回后直接 RETRY，没有停止临时 watcher。与上游 [#52242](https://github.com/spring-projects/spring-boot/issues/52242)、[4.1.x 对应问题 #52440](https://github.com/spring-projects/spring-boot/issues/52440) 一致；上游补丁为 finally 中调用 watcher.stop()，见 [修复提交](https://github.com/spring-projects/spring-boot/commit/b4a6563cdd9a5e88eebb892969e88fa1ba1fc7f6)。
- Maven 编译分批写出 class 文件时，自动热重启可能碰到中间状态而启动失败，失败监听器长期累积。不是每个测试用例应当启动一次后端，也不是余额投影必须持续占用如此高的 CPU。
- 选择常规后端稳定运行：在 Maven run 插件的 **JVM systemPropertyVariables** 中设置 `spring.devtools.restart.enabled=false`，在 DevTools 初始化前禁用 restart。配置适用于 `mvnw spring-boot:run` 及两个启动脚本，保留 8080；不改账务源码、数据库或整个 Spring Boot 版本。
- 本次是运行方式修复，未回移上游库补丁。显式覆盖此 JVM 参数重新启用旧版 DevTools，仍会进入其有缺陷的失败重试路径。

## 更新工作流

测试持续复用已启动的后端。编译检查使用 `mvnw -q -DskipTests compile`，它不再自动应用变更；一批后端源码确实需要更新到服务时执行 `start-backend.ps1` 一次，待健康后再验证接口。已同步 AGENTS.md、README、RUNBOOK；后续不以测试数量决定重启次数。

## 实际验证

通过 `start-backend.ps1` 启动唯一常规 8080 后端，PID **15180**。`jcmd VM.system_properties` 验证 JVM 参数为 false，启动线程为 main。运行：

```powershell
.\scripts\verify_backend_lifecycle.ps1 -RunUnitTests -OutputPath docs/plans/execution-records/evidence/backend-lifecycle-stable.json
```

初始、两轮 compile、9 项单元测试之后，四个快照均满足：

- 同一后端 PID 15180，启动日志中的 `Started AccountingApplication` 始终只有 1 次。
- File Watcher 线程 **0 → 0 → 0 → 0**。每轮编译后还主动修改主 class 时间戳并等待，确保增量编译无变更时也能覆盖 classpath 变动场景。
- 8080 健康 UP，平台管理只读接口返回 200。没有另开后端、没有 Spring 测试上下文、没有写业务账套。
- 9 项测试通过：BalanceProjectionWorkerTest 4、BalanceProjectionServiceTest 2、Stage4BackendPerformanceTest 3。
- 空闲采样 5006.31ms，进程 CPU 增量 15.62ms，6 逻辑处理器折算 **0.052%**。这是单次空闲样本，不是长期 CPU 保证。

完整结果见 [backend-lifecycle-stable.json](evidence/backend-lifecycle-stable.json)。验证脚本保留，后续可复跑确认编译和测试未重启服务。

## 本地合并与当前状态

修复 `ab41fb1` 已从 `codex/devtools-watcher-lifecycle` 本地合并为 `f6d23d9`。main 与已验收分支的配置、验证约定和脚本一致；合并后同一 PID 15180 的 8080 健康 UP、管理只读接口 200、JVM restart 属性为 false、File Watcher 为 0，见 [backend-lifecycle-main.json](evidence/backend-lifecycle-main.json)。没有为合并复核重启服务或重复跑测试。

Graphify AST 更新完成（5579 节点、17514 边）；只读操作和测试继续复用当前后端。未推送、未部署，R09-B 尚未实施。
