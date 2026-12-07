# dm8-dmq

**在 macOS（以及任何没有 disql 的机器）上用 JDBC 从命令行操作达梦 DM8。**
纯 Java 单文件 + `DmJdbcDriver18.jar`，不需要 disql、不需要 Docker，退出码真实，可直接接进脚本与 CI。

> 姊妹项目：[dm8-disql](https://github.com/AbelKeithsun/dm8-disql) —— 面向已装 disql 的 Linux / 容器环境的包装脚本与技能。

## 为什么需要它

达梦官方只提供 **Windows / Linux** 版 disql，**没有 macOS 构建**。mac 上常规做法是开一个 DM8 容器再 `docker exec disql`，但这意味着：

- 每台机器都要装 Docker、拉镜像、起容器；
- 容器内的 disql 还带着 locale、`LD_LIBRARY_PATH`、密码引号等一堆坑（见姊妹项目 dm8-disql）；
- 脚本模式下 disql **退出码恒为 0**，出错也返回成功，CI 里等于没有门禁。

`dmq` 直接走达梦 JDBC 驱动连服务端，**DDL / DML / 查询 / PL/SQL / 存储过程 / 事务全部实测可用**，启动快、无容器依赖、退出码真实（0 成功 / 1 出错 / 2 用法或环境错误）。

## 特性

- 单文件 Java 实现（[`scripts/Dmq.java`](scripts/Dmq.java)），无构建工具、无第三方依赖，首次运行自动编译并缓存到 `~/.cache/dmq`
- 支持 `-e` 一次性 SQL（可重复）、`-f` 脚本、stdin 管道、交互式
- 自带 SQL 分句器：正确处理字符串/注释里的 `;`、PL/SQL 块、`/` 结束符
- `--tx` 手工事务（全成功 commit、任一失败 rollback）、`--no-header` 纯数据输出、`--dump` 调试分句、`-o` 结果落盘
- **退出码真实**：`0` 成功 / `1` SQL 出错 / `2` 用法或环境错误
- 连接参数支持环境变量（`DM_DSN` / `DM_USER` / `DM_PASSWORD`），口令不必进 shell 历史
- 同时是一个 Agent Skill：仓库根目录的 [`SKILL.md`](SKILL.md) 可直接被支持 skills 的 AI 工具加载

## 环境要求

| 项 | 要求 |
|---|---|
| 操作系统 | macOS / Linux / Windows(WSL) 均可 |
| JDK | 11+（实测 Java 17，需要 `javac`） |
| 数据库 | 可连通的达梦 DM8（本工具只是客户端，不附带服务端） |
| 驱动 | `DmJdbcDriver18.jar`（不入库，安装脚本自动获取，见下） |

```bash
# macOS 安装 JDK 示例
brew install openjdk@17
# 确认 javac 可用
javac -version
```

## 安装 CLI（约 10 秒）

```bash
git clone https://github.com/AbelKeithsun/dm8-dmq.git
cd dm8-dmq
scripts/install.sh          # 取驱动 + 软链到 ~/.local/bin/dmq
dmq -h                      # 看到用法即安装成功
```

`install.sh` 只创建**符号链接**（`~/.local/bin/dmq -> <repo>/scripts/dmq`），不复制文件：
以后改 `scripts/Dmq.java`，PATH 上的 `dmq` 立即生效（下次运行自动重新编译）。

指定安装目录：

```bash
scripts/install.sh /usr/local/bin
```

如果 `~/.local/bin` 不在 PATH：

```bash
export PATH="$HOME/.local/bin:$PATH"   # 写进 ~/.zshrc 或 ~/.bashrc
```

### 驱动从哪来

`lib/DmJdbcDriver18.jar` 约 1.3MB，**不作为二进制入库**。`fetch-driver.sh` 按以下顺序获取：

1. 命令行第一个参数：`scripts/fetch-driver.sh /path/to/DmJdbcDriver18.jar`
2. 环境变量 `DMQ_JAR`
3. `~/.local/share/dmq/DmJdbcDriver18.jar`
4. 本机 Maven 库 `~/.m2/repository/com/dameng/DmJdbcDriver18/<版本>/`
5. 以上都没有则从 **Maven Central** 下载 `com.dameng:DmJdbcDriver18:8.1.3.140`

达梦安装包自带驱动：`<DM安装目录>/drivers/jdbc/DmJdbcDriver18.jar`，直接拷过来即可。
另外，达梦的**服务端容器镜像不含 JDBC 驱动**，别指望从容器里取。

### 卸载

```bash
rm ~/.local/bin/dmq          # 只删软链，仓库目录可保留
rm -rf ~/.cache/dmq          # 可选：清编译缓存
```

## 安装成 Agent 技能

本仓同时是一个标准 Agent Skill（`SKILL.md` + `references/` + `scripts/`）。任何支持「按目录加载技能」的工具都可以用：

```bash
# 方式 A：项目级（推荐，随项目走）
mkdir -p <你的项目>/.agents/skills
cp -R dm8-dmq <你的项目>/.agents/skills/

# 方式 B：用户级（DSH 等）
cp -R dm8-dmq ~/.agents/skills/

# 方式 C：Claude Code 风格目录
cp -R dm8-dmq <你的项目>/.claude/skills/
```

安装后把下面的触发语交给 Agent 即可自动选中本技能：

> 用 dmq 连一下达梦，查 `SYS_USER` 的表结构；或者「mac 上没有 disql，用 dmq 跑这个 SQL 脚本」。

注意：**技能只提供文档与脚本，不会自动安装 CLI**。首次使用仍需执行一次 `scripts/install.sh`（或在技能目录内直接调用 `scripts/dmq`，它会自行定位同目录的 `Dmq.java` 与 `lib/` 驱动）。

## 使用

### 一次性 SQL

```bash
# 单条
dmq -d 127.0.0.1:5236 -u APP_USER -p 'P@ss#1' -e "select 1 from dual;"

# 一条 -e 里多条语句（用 ; 分隔）
dmq -d ... -u ... -p ... -e "select count(*) from sys_user; select user from dual;"

# 多个 -e：每段独立输入，不会被拼成一条
dmq -d ... -u ... -p ... -e "select 1 from dual;" -e "select 2 from dual;"
```

### 跑脚本 / 管道 / 事务

```bash
dmq -d ... -u ... -p ... -f init.sql              # 执行脚本（UTF-8）
echo "select 1 from dual;" | dmq -d ... -u ...    # stdin
dmq -d ... -u ... -p ... --tx -f load.sql         # 手工事务：全成功 commit，任一失败整体 rollback
dmq -d ... -u ... -p ... --dump -f a.sql          # 只打印分句结果，不执行
```

### 输出控制

```bash
dmq ... -o out.txt -e "select ...;"      # 同时写终端与文件（含连接头与完成统计）
dmq ... --no-header -e "select ...;"     # 不打印列名与分隔线，适合 grep/awk
```

### 连接参数

| 参数 | 环境变量 | 说明 |
|---|---|---|
| `-d HOST:PORT` | `DM_DSN` | 服务端地址 |
| `-u USER` | `DM_USER` | 用户名 |
| `-p PWD` | `DM_PASSWORD` | 口令（推荐环境变量，避免进 `ps` / shell 历史） |

```bash
export DM_DSN=db.example.com:5236
export DM_USER=APP_USER
export DM_PASSWORD='P@ss#1'
dmq -e "select * from v\$version;"
```

### 全部选项

| 选项 | 说明 |
|---|---|
| `-e "SQL"` | 直接执行（可重复，每段独立） |
| `-f FILE` | 执行脚本文件（UTF-8），与 `-e` 互斥 |
| `-o FILE` | 结果同时写终端与文件 |
| `--tx` | 关闭自动提交；全成功 commit，任一失败 rollback 并返回 1 |
| `--no-header` | 不打印列名与分隔线 |
| `--dump` | 打印每条语句的最终 SQL |
| `-h` / `--help` | 用法 |

其他环境变量：`DMQ_JAR`（显式指定驱动）、`DMQ_CACHE`（编译缓存目录，默认 `~/.cache/dmq`）。

## 与 disql 的差异（重点）

| 维度 | dmq | disql |
|---|---|---|
| 事务默认 | **autoCommit=true，跑完即落库** | AUTOCOMMIT OFF（但进程退出时提交） |
| 手工事务 | `--tx` | `set autocommit off` + 显式 `commit/rollback` |
| 元命令 | 无（`desc`/`spool`/`set`/`show`/`conn` 都不支持） | 支持 |
| DDL | 隐式提交，`--tx` 保护不了 | 同 Oracle / 达梦语义 |
| 退出码 | **真实**（出错返回 1） | 脚本模式**恒 0**，需扫描 `[-xxxxx]` |
| 遇错行为 | 立即中止后续语句 | 脚本模式通常继续执行 |

> 需要 `desc`、`spool`、生产现场 disql 口径时，请用姊妹项目 [dm8-disql](https://github.com/AbelKeithsun/dm8-disql)。

## 五条铁律（踩坑总结）

1. **以 `--` 注释开头的 PL/SQL** 会被服务端误报 `[-2007]`；dmq 已自动剥掉每条语句的**前导**注释。
2. **PL/SQL 块内的 `;` 不是分隔符**：dmq 做关键字配平，`end;` 处自动收尾，`/` 可省略（补 `/` 仍最稳）。
   报 `-2007` 且指向"下一条语句首关键字"时，用 `--dump` 确认块是否被切开。
3. **密码含 `@` / `#` 用单引号**；敏感 SQL 走 `-f`（600 权限）或 stdin，别用 `-e`（会进 `ps`）。
4. **写操作前先同条件 `select count(*)`**；生产库 `update/delete/drop/truncate` 必须人工确认；DDL 不可回滚。
5. **`dbms_output.put_line` 在 dmq 里不显示输出**，别拿它做验证；写临时表回查或直接 `select 表达式`。

更完整的分句算法、输出格式、元命令对照、错误码速查见 [`references/dmq-reference.md`](references/dmq-reference.md)。

## 常用查询

```sql
-- 表清单
select table_name from user_tables where table_name like 'APP%' order by table_name;
-- 表结构
select column_name, data_type, data_length, nullable from user_tab_columns
 where table_name = 'SYS_USER' order by column_id;
-- 建表 DDL（真换行，可直接执行）
select dbms_metadata.get_ddl('TABLE','SYS_USER','APP_SCHEMA') from dual;
-- 实例参数与兼容性
select para_name, para_value from v$dm_ini
 where para_name in ('LENGTH_IN_CHAR','COMPATIBLE_MODE','MAX_SESSIONS');
-- 版本 / 会话
select build_version, svr_version from v$instance;
select sess_id, user_name, clnt_ip, state from v$sessions;
```

```bash
dmq -d ... -u ... -e "select dbms_metadata.get_ddl('TABLE','SYS_USER','APP_SCHEMA') from dual;" -o ddl.sql
```

## 故障排查

| 现象 | 处理 |
|---|---|
| `dmq: 找不到达梦 JDBC 驱动` | 跑 `scripts/fetch-driver.sh`，或 `export DMQ_JAR=/path/to/DmJdbcDriver18.jar` |
| `dmq: 需要 JDK（javac）` | 安装 JDK 并确保 `javac` 在 PATH |
| `dmq: 找不到源码 .../Dmq.java` | 启动器必须与 `Dmq.java` 同目录；仓库整体搬走后重跑 `install.sh` |
| `[-2007]` 语法错，位置指向下一条语句 | 多半是 PL/SQL 块没切开：`--dump` 看是否两条 SQL 落在同一段 |
| `[-2106]` / `[-2111]` | 表/列不存在：核对 schema 与对象名（大小写不敏感模式下以 `user_tables` 为准） |
| `[-6602]` | 唯一约束冲突 |
| `[-70028]` | 连不上：先 `nc -vz HOST 5236`，JDBC URL 形如 `jdbc:dm://HOST:PORT` |
| 中文乱码 | 启动器已带 `-Dfile.encoding=UTF-8`；确认脚本文件本身是 UTF-8 |

## 附加工具

[`scripts/dm8-graceful-stop.sh`](scripts/dm8-graceful-stop.sh)：某些 DM8 容器镜像的 PID 1 不转发 SIGTERM，
`docker stop` 会超时并 SIGKILL（ExitCode=137，数据目录不可直接拷贝）。该脚本直接给容器内 `dmserver`
发 SIGTERM 并校验日志里的 `SYSTEM SHUTDOWN SUCCESS`，用于物理备份前的优雅停库：

```bash
scripts/dm8-graceful-stop.sh <容器名>     # 退出码 0=优雅停库成功
```

## 目录结构

```
dm8-dmq/
├── SKILL.md                     # Agent 技能说明（触发场景 / 用法 / 铁律）
├── README.md
├── LICENSE
├── scripts/
│   ├── Dmq.java                 # 单文件 Java 客户端
│   ├── dmq                      # bash 启动器（定位源码/驱动、自动编译）
│   ├── install.sh               # 取驱动 + 软链到 PATH
│   ├── fetch-driver.sh          # 驱动获取（本地 / Maven / 中央仓下载）
│   └── dm8-graceful-stop.sh     # 可选：容器优雅停库
├── references/
│   └── dmq-reference.md         # 选项 / 输出 / 分句算法 / 错误码速查
└── lib/
    └── .gitignore               # 驱动 jar 不入库
```

## 开发

```bash
# 修改 Java 源码后无需安装：启动器检测到源码更新会自动重编译
scripts/dmq -h

# 语法自检
bash -n scripts/dmq scripts/install.sh scripts/fetch-driver.sh

# 手动编译（等价于启动器做的事）
javac -cp lib/DmJdbcDriver18.jar -d /tmp/dmq-build scripts/Dmq.java
```

- `scripts/Dmq.java`：`splitSql()` 状态机分句、`runOne()` 执行、`printRs()` 表格渲染（CJK 按 2 列宽对齐）。
- 新增开关：在 `main()` 的 `switch` 加 `case`，再补 `usage()`。

## License

[MIT](LICENSE) © 2026 AbelKeithsun

达梦、DM8、DIsql 是达梦数据库股份有限公司的商标/产品名，本项目与达梦官方无隶属关系。
使用本项目连接生产库前请自行评估风险；所有写操作请先确认影响面。
