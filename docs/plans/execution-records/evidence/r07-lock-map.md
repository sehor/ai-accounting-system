# R07 实际锁图与选定边界

2026-11-09，基线 8a173d3，本地 PostgreSQL 16.10；本文记录已实施的锁边界，实际验收见 R07.md 与 r07-tests.txt。

## 模式和事务范围

- 同账套写命令／worker：先 `ledger FOR NO KEY UPDATE`，持有至调用事务提交或回滚；同类写入互斥。
- 普通明细缓存查询是已有读写事务：先 `ledger FOR SHARE`，然后 epoch 建立／缓存状态／缓存行。多个查询可并行，与写命令互斥；不改变其他纯读取事务。
- 不修改账套主键；`NO KEY UPDATE` 与外键检查的 `KEY SHARE` 兼容，避免非业务写入（导入预检、文档、审计等）持 FK 锁时的升级循环。`SHARE` 与命令锁冲突。
- 权限：各模块命令入口先校验权限，再锁账套，再校验权限；等待期间撤权不能继续写。复用模块仓储，不引入跨模块内部依赖。
- 依据：[PostgreSQL 16 行锁模式和冲突表](https://www.postgresql.org/docs/16/explicit-locking.html#LOCKING-ROWS)。

## 路径清单

| 路径／所有者 | 账套之后取得的资源／顺序 | 排除循环的边界 |
| --- | --- | --- |
| DefaultVoucherService 创建（含 Agent／生成来源） | 幂等唯一键 → 期间 UPDATE → 编号 advisory → 凭证／分录 → epoch → 缓存状态 → 审计／事件／投影状态 | create 私有命令边界在幂等 INSERT 前锁账套；不只在 append 锁账套 |
| 凭证修改／生成替换／删除／恢复修订 | 期间（双 UUID 稳定顺序）→ 编号 → 凭证／分录／来源／修订 → epoch → 缓存状态 → 事件／投影状态 | 公开写入所用命令授权辅助方法在读取业务状态前锁账套；乐观版本条件保留 |
| 凭证校验／提交／审核／拒绝／记账 | 凭证状态、epoch、缓存状态；记账先锁期间 | 同一写命令边界，含不会发布余额事件的状态变化 |
| DefaultVoucherRenumberService.execute | 操作 advisory → 期间 UPDATE → 号码 advisory → 凭证按 id → epoch／缓存状态 → 修订／操作结果 | 账套锁移到操作 advisory 前，KEY SHARE 改为命令锁；预览保持只读 |
| DefaultLedgerService 关账／重开 | 期间 UPDATE → 投影校验／关闭检查 → 期间状态 → finalized/reopened → 审计 | 已有账套优先顺序；权限锁后重检保留 |
| 期初替换／确认／导入 | 期初／维度组合／明细 → 期间／事件／投影状态 → 修订 | 所有入口先账套；期间只在账套独占范围内访问 |
| 科目 create/update/overwrite/delete／编码规则／Agent ensure | 科目／父层级 → epoch → 缓存状态 → ledger.version → 维度要求／修订 | 之前 version 更新相当于后置 root 锁；现服务命令边界已先取得 root 命令锁 |
| 科目导入 commit | header 普通 SELECT → 账套 → 重读 header／版本校验 → 科目／层级 → epoch／缓存 → import 状态／审计 | findHeader 没有行锁，前读不形成反向边；commit 锁后权限重检；重构／追加内部复用账套锁 |
| 科目导入 preview/decide | 导入 header／rows、科目普通读取、ledger 外键 KEY SHARE | 不会再请求账套写锁；与 NO KEY UPDATE 兼容，不形成回边 |
| DefaultPeriodClosingService generate/reset/settings | 步骤 INSERT/UPDATE 或 FOR UPDATE → 固定资产／生成凭证 → 期间／余额事件 | 必须在 ensureStep、stepForUpdate、清来源引用前锁账套；R06 待核对保护保留 |
| DefaultFixedAssetService 所有写入口 | 类别／资产／变更／处置／折旧批次及明细 → 生成凭证／期间／epoch／事件 | 首次生成、重生成、撤销、处置反转、资产增改删复制和导入共用命令授权；原三处后置锁移除 |
| 普通投影 worker | 账套 NO KEY UPDATE SKIP LOCKED → 账户／辅助投影及期间科目 FK KEY SHARE → projection_state | 同一账套串行，忙账套跳过；事件清理只锁事件、不再请求账套，无回边 |
| 重建申请 | 账套 → active job 检查 → job/audit INSERT → projection_state | 与重建 worker 同顺序；重叠申请的检查处于账套锁内 |
| 重建 worker | 先选择有任务的账套 NO KEY UPDATE SKIP LOCKED → 本账套任务按 created_at/id FOR UPDATE SKIP LOCKED → 投影／状态 → job 完成 | 消除 job→ledger；多 worker 可取不同账套，不会先占同账套任务等待 root |
| worker 失败记录 | 回滚后新事务：账套 → job（重建）→ projection_state | 失败方法也遵循账套优先；已成功 job 不再覆盖状态为 FAILED |
| 普通明细缓存建立／刷新 | 账套 SHARE → epoch INSERT DO NOTHING → state INSERT/UPDATE锁 → checkpoint 删除重建 → state 统计／水位 | V59/V60 的写触发器 epoch→state 与缓存 state→epoch/FK 由账套互斥排除；缓存读之间同顺序建立 epoch，无写锁升级 |

V59/V60 已逐条核对：凭证 INSERT/DELETE/关键字段 UPDATE、分录写入、科目层级变动均 bump epoch 后更新缓存状态。
这些生产写入口均纳入上述命令边界。没有变更触发器，没有依靠超时或重试验收。

补充：Kingdee 导入逐条调用凭证命令（同一外层事务重入账套锁）；票据提取先普通读取再调用凭证命令，没有先持凭证／期间／缓存写锁。
账套创建／恢复针对新账套 ID 初始化，无其他事务可预先通过账套权限并竞争其业务行。
维度及账套配置写入也通过账套命令边界；成员更新／删除原本就是账套优先。
