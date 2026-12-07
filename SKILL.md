---
name: dm8-dmq
description: 当需要在 macOS（或任何没有 disql 的机器）上从命令行操作达梦 DM8 时使用——需要连库查询、执行 DDL/DML、跑 SQL 脚本或 PL/SQL 块、批量改数据、取表结构与建表 DDL、查实例参数与会话、手工事务提交/回滚、把结果落盘，或用退出码把达梦操作接进脚本/CI 时。触发词：macOS 上没有 disql、disql 装不了、不想开 Docker 连达梦、达梦 JDBC、DmJdbcDriver18、dmq。
---

# 达梦 DM8 命令行操作（dmq · JDBC 版）

> 独立开源项目：<https://github.com/AbelKeithsun/dm8-dmq>。安装、目录结构、故障排查见仓库 [README](README.md)。

## 为什么有它 / 何时用哪个

达梦只出 **Windows / Linux** 版 disql，**没有 macOS 构建**，所以 mac 上要么开容器、要么走 JDBC。
`dmq` 走的就是 JDBC（`DmJdbcDriver18.jar`），与 disql 连的是同一个服务端接口：**DDL / DML / 查询 / PL/SQL / 存储过程都能跑**，实测通过。

| 场景 | 用谁 | 理由 |
|---|---|---|
| 日常查询、DDL/DML、跑脚本、批量改数 | **dmq** | 本机原生、无需容器、启动快、**退出码真实**（disql 脚本模式恒返回 0） |
| 需要 `desc` / `spool` / `set` 等 disql 元命令 | **dm8-disql**（姊妹项目） | 这些是 disql 客户端功能，JDBC 没有（对照表见 references） |
| 投产前复验、生产现场口径 | **dm8-disql** | 生产实际使用的客户端是 disql，别让客户端差异制造意外 |
| 本机开发库（Docker 里的 DM8） | 两者都行 | dmq 连 `127.0.0.1:5236` 一样通 |

## 安装（一次性，约 10 秒）

```bash
git clone https://github.com/AbelKeithsun/dm8-dmq.git
cd dm8-dmq
scripts/install.sh              # 取驱动 + 软链到 ~/.local/bin/dmq
dmq -h                          # 看到用法即成功
```

- 驱动（`lib/DmJdbcDriver18.jar`，1.3MB）**不入 git**，靠 `install.sh` 自动调 `fetch-driver.sh` 获取
  （优先本地已有 jar / `$DMQ_JAR` / Maven 本地库，都找不到时从 Maven Central 下载 8.1.3.140）；
  也可显式指定：`scripts/fetch-driver.sh /path/to/DmJdbcDriver18.jar`。
- `install.sh` 只建**符号链接**，不是复制：改了 `scripts/Dmq.java`，PATH 上的 `dmq` 立即生效（下次运行自动重编译）。
- 依赖：JDK（`javac`，实测 Java 17）。编译产物缓存于 `~/.cache/dmq`。

## 首选入口：`scripts/dmq`

```bash
S=scripts/dmq

$S -d HOST:5236 -u USER -p 'PWD' -e "select 1 from dual;"    # 一次性 SQL（同一条 -e 里多条用 ; 隔开）
$S ... -e "select 1 from dual;" -e "select 2 from dual;"     # -e 可重复：每段独立，不会被拼成一条
$S -d HOST:5236 -u USER -p 'PWD' -f script.sql               # 跑脚本
echo "select ...;" | $S -d HOST:5236 -u USER -p 'PWD'        # 标准输入 / 管道
$S ... --tx -f load.sql                                      # 手工事务：出错整体 rollback，成功统一 commit
$S ... -o out.txt -e "select ...;"                           # 结果同时落盘（含连接头与"完成"统计行）
$S ... --no-header -e "select ...;"                          # 只出数据，方便 grep/管道
$S ... --dump -f a.sql                                       # 打印每条的最终 SQL（调试脚本切分）
```

连接参数也可用环境变量，避免密码进 shell 历史 / 进程表：
`DM_DSN` / `DM_USER` / `DM_PASSWORD`（命令行参数优先）。

```bash
export DM_PASSWORD='...'
dmq -d 127.0.0.1:5236 -u APP_USER -e "..."       # 本机 Docker 实例
dmq -d db.example.com:5236 -u APP_USER -e "..."  # 远端实例（口令走 DM_PASSWORD，别写进文档/脚本）
```

## 与 disql 的五个语义差异（必须知道）

1. **事务默认值相反**：JDBC 默认 `autoCommit=true`——`dmq -e "update ..."` 跑完即落库；
   disql 默认 `AUTOCOMMIT OFF`（但进程退出时也提交）。要"先看再提交"用 **`--tx`**。
2. **没有元命令**：`desc` / `spool` / `set` / `show` / `start` / `conn` 都不存在，等价写法见
   [references/dmq-reference.md](references/dmq-reference.md)（例：`desc t` → 查 `user_tab_columns`；
   取建表 DDL → `select dbms_metadata.get_ddl('TABLE','T','SCHEMA') from dual`）。
3. **DDL 隐式提交**：`create/drop/alter/truncate` 不受 `--tx` 保护（与 Oracle 一致），
   DDL 与 DML 混在一个 `--tx` 脚本里时要想清楚。
4. **退出码真实**：出错返回 **1** 并打印 `[-错误码]`，可用于 CI / 自动化；
   disql 的脚本模式即使报错也返回 0（那边得靠扫 `[-xxxxx]` 模式）。
5. **遇错即停**：脚本里任一语句失败就**中止后续语句**并返回 1（实测），
   而 disql 脚本模式通常继续往下跑。批量脚本要么拆成可重入的小段，要么接受"从头跑到断点"。

## 五条铁律（都是踩过的坑）

1. **以 `--` 注释开头的 PL/SQL 语句会被达梦服务端误报 `[-2007] 语法分析出错`**。
   `dmq` 已经自动剥掉每条语句的**前导**注释来规避；但**别把注释删成半行**——剥注释只处理语句最前面。
2. **PL/SQL 块里的 `;` 不是语句分隔符**：`begin ... ; end;` 必须整体作为一条发出去。
   `dmq` 按 disql 习惯识别 `begin/declare/create [or replace] procedure|function|trigger|package|type|java`
   为块，并做**关键字配平**：`end;`（`begin`/`case` 计数归零）就收尾，**所以 `/` 可以省略**——
   块后直接跟下一条语句也能正确切开（含 `for…end loop`、`if…end if`、`case…end case`、
   声明段自带 `;` 的 `create procedure … as v int; begin … end;`，均已实测）。
   写脚本时照 disql 习惯补一行 `/` 仍然最稳。**若仍报 `-2007` 且报错位置指向后一条语句的首关键字，
   就是块没切开**：`--dump` 里两条 SQL 落在同一段 `---- SQL ----` 即确诊。
3. **密码带 `@`/`#`/`!` 时用单引号包住**：`-p 'P@ss#1'`；更推荐 `export DM_PASSWORD=...`。
   注意 `-p` 会进 shell 历史与 `ps`，而 **`-e` 的 SQL 文本同样会进 `ps`**——SQL 里若含敏感值（身份证、口令），
   走 `-f 文件`（文件权限 600）或 stdin，别用 `-e`。
4. **写操作前先 `select count(*)` 同条件确认影响面**；对**生产库**执行 `update/delete/drop/truncate` 必须让用户确认。
   `--tx` 是"能回滚"的保障，但 **DDL 回滚不了**（见上）。
5. **`dbms_output.put_line` 的输出在 dmq 里根本不会显示**（`dbms_output.enable()` 也一样，实测无输出）。
   别用它做验证，否则会误判成"没执行/没落库"。要看结果就写进临时表再 `select`，或直接用 `-e "select 表达式"`。

## 完成前自检

1. 命令原文 + 真实输出都贴出来了（不是"应该能跑"）；
2. **写操作的落库/删净不靠 `影响行数` 自证**：① 用**新的 dmq 调用（新连接）**回查；
   ② 删除类操作做**负向探针**（再查一次应报 `[-2106]`）；③ 查 `user_recyclebin`；④ 残留按 `%前缀%` 模糊匹配复验为 0。
   现成的残留检查 SQL 见 [references/dmq-reference.md](references/dmq-reference.md) §6；
3. 注意 **PL/SQL 块打印的 `影响行数` 不等于块内 DML 行数之和**（实测循环更新 2 行只报 1），必须回查确认；
4. 交代清楚连的是哪个实例（`host:port` + 用户 + schema），以及是否带 `--tx`；
5. 报错时先看 `[-错误码]`：`-2106` 表/视图不存在、`-2111` 列名不存在、`-6602` 唯一约束冲突、
   `-2007` 语法（优先怀疑注释/块切分）、`-3517` 过程参数不匹配（如 `sp_tabledef` 少传 schema）、`-70028` 连不上。

更全的选项、输出格式、分句算法、元命令对照、错误码速查与常用查询片段见
[references/dmq-reference.md](references/dmq-reference.md)。
