# dmq 参考手册（选项 / 输出 / 分句算法 / 元命令对照 / 错误码 / 常用查询）

配套 [SKILL.md](../SKILL.md)。`dmq` = 纯 Java + 达梦 JDBC 驱动（`DmJdbcDriver18.jar`）的命令行客户端，
源码见 [`scripts/Dmq.java`](../scripts/Dmq.java)（单文件，约 400 行，无需构建工具）。

---

## 1. 全部选项

| 选项 | 说明 |
|---|---|
| `-d HOST:PORT` | 连接地址（或用 `DM_DSN`），例 `db.example.com:5236` |
| `-u USER` | 用户名（或用 `DM_USER`） |
| `-p PWD` | 口令（或用 `DM_PASSWORD`；**推荐用环境变量**，`-p` 会进 shell 历史与进程表） |
| `-e "SQL"` | 直接执行；**可重复给出，每个 `-e` 是一段独立输入，相邻 `-e` 不会被拼成一条**（同一条 SQL 内多条语句用 `;` 分隔） |
| `-f FILE` | 执行脚本文件（UTF-8）；与 `-e` 互斥 |
| （无 `-e`/`-f`） | 从标准输入读，例 `echo "select 1 from dual;" \| dmq`；交互式 TTY 下直接打印用法 |
| `-o FILE` | 结果**同时**写终端与文件（类 disql 的 `spool`，但不需要 `spool off`） |
| `--tx` | 关闭自动提交：全部成功才 `commit`，任一条失败则 `rollback` 并以退出码 1 结束 |
| `--no-header` | 不打印列名与分隔线，便于 `grep`/`awk` 取数 |
| `--dump` | 打印每条语句最终的 SQL（调试脚本切分） |
| `-h` / `--help` | 用法 |

退出码：`0` 成功、`1` SQL 执行出错（打印 `[-错误码]` + 失败语句）、`2` 用法/环境错误（缺参数、缺驱动、缺 javac）。
`dmq -h` 列出上面全部开关与连接环境变量（`DMQ_JAR`/`DMQ_CACHE` 也在其中）。

环境变量：`DM_DSN` / `DM_USER` / `DM_PASSWORD`（连接）、`DMQ_JAR`（显式指定驱动）、`DMQ_CACHE`（编译缓存目录，默认 `~/.cache/dmq`）。
⚠️ `-e` 的 SQL 文本连同 `-p` 的口令都会出现在 `ps` 与 shell 历史里；SQL 含敏感值（证件号、口令）时改用 `-f 文件`（600 权限）或 stdin。

## 2. 输出格式

```
已连接 8.1.4.80（APP_USER@db.example.com:5236），3 条语句
语句执行成功（CREATE，28 ms）
影响行数：1（17 ms）
id  name  memo
------------------------
1   张三  第一条
(3 行，17 ms)

完成：3/3 条，用时 412 ms
```

- 连接头：服务端版本、用户、地址、语句条数；末尾是执行统计。
- `-o 文件` 落盘的是**完整流**（含"已连接 …"头与末尾"完成：n/m 条"统计行），不是纯结果集；要纯数据配 `--no-header` 再自己剥头尾。
- **PL/SQL 块打印的 `影响行数：N` 不可当作块内 DML 行数之和**：实测块内循环更新 2 行、它只报 1（返回的是最后一条语句的计数）。块内改了几行必须用 SQL 回查。

报错时（退出码 1，且不继续执行后续语句）：

```
[-6602]: 违反表[TMP_X]唯一性约束条件[CONS134218813]
失败语句：insert into TMP_X(id) values (99)
（已回滚本次事务）        ← 仅 --tx 模式
```

## 3. 脚本怎么被切分（分句算法）

写脚本时按 disql 的老习惯写就对了：

| 输入 | 行为 |
|---|---|
| `;` 结尾的普通语句 | 一条一条执行 |
| `'...'` 字符串内的 `;` | 不切分（转义 `''` 也正确处理） |
| `"..."` 引号标识符内的 `;` | 不切分 |
| `--` 行注释、`/* */` 块注释内的 `;` | 不切分 |
| `begin` / `declare` / `create [or replace] procedure\|function\|trigger\|package\|type\|java` 开头的块 | 整体作为一条，**块内的 `;` 不作为分隔符**；结束判据有三条：① **关键字配平后的 `end;`/`end <标识符>;`**（`begin`/`case` 计数归零，`end if`/`end loop` 不计入）→ 自动收尾；② **单独一行的 `/`**；③ 文件末尾。所以 `/` 可省，块后直接接语句也能切开 |
| 语句最前面的注释行 | 发送前剥掉（见 §4 坑 1） |

被剥掉的只有**语句开头**的注释；语句中间的注释原样发送。

## 4. 与 disql 的差异 / 元命令对照

| disql 里这么做 | dmq 的等价做法 |
|---|---|
| `desc T` | `dmq -e "select column_name,data_type,data_length,nullable from user_tab_columns where table_name='T' order by column_id;"` |
| `spool /tmp/o.txt` … `spool off` | `dmq -o /tmp/o.txt -e "..."`（结果同时上屏与落盘） |
| `start a.sql` / `@a.sql` / `\`a.sql` | `dmq -f a.sql` |
| `set autocommit on` | 默认就是自动提交；反过来要手工事务用 `--tx` |
| `set heading off` | `--no-header` |
| `show` / 查参数 | `dmq -e "select para_name,para_value from v\$dm_ini where para_name in ('LENGTH_IN_CHAR','COMPATIBLE_MODE');"` |
| `conn U/P@H` | 换一组 `-d/-u/-p` 重新调用 |
| 取建表 DDL | `dmq -e "select dbms_metadata.get_ddl('TABLE','T','SCHEMA') from dual;"`（真换行、可直接执行；`sp_tabledef` 是备选，见 §4 坑 3） |
| `commit;` | 自动提交模式下无需；`--tx` 模式在结束时自动提交 |

**五个语义差异**（详见 SKILL.md）：① 事务默认值相反（JDBC 默认自动提交）；② 没有元命令；
③ DDL 隐式提交、`--tx` 保护不了；④ 退出码真实（1=出错）；⑤ 遇错即停（后续语句不执行，实测）。

### 实测踩过的坑

1. **以 `--` 注释开头的 PL/SQL 语句会被服务端误报 `[-2007] 语法分析出错`**。
   例：`-- 说明\ncreate or replace procedure P as begin null; end;\n/` → `[-2007]`；
   去掉那行注释立刻成功。`dmq` 已自动剥掉每条语句的前导注释来规避（只剥前导，不影响语句中间）。
2. **块内的 `;` 不能当分隔符**：`begin null; end;` 若被拆成 `begin null` + `end` 就会 `[-2007]`，
   而且**报错位置会指向后一条语句的首关键字**（极具误导性）。`dmq` 现在会关键字配平、在 `end;` 处自动收尾
   （`for…end loop`、`if…end if`、`case…end case`、带声明段的 `create procedure … as v int; begin … end;` 均已实测）；
   写脚本时补一行 `/` 仍是最稳习惯。**判据**：报 `-2007` 且指向"下一条语句开头"时，用 `--dump` 看是否两条 SQL
   落在同一段 `---- SQL ----` 之间——是则块没切开。
3. **取建表 DDL：主推 `dbms_metadata.get_ddl`，不要用 `sp_tabledef` 的产出直接执行**：
   `call sp_tabledef('SCHEMA','T')` 能出 DDL，但换行被渲染成字面量 `\n`，**复制粘贴不可执行**；
   且它**必须带 schema**，写成 `call sp_tabledef('T')` 会报 `[-3517] 参数不兼容或不匹配`。
   可执行版本：`select dbms_metadata.get_ddl('TABLE','T','SCHEMA') from dual;`（实测真换行、可直接 `-o` 落盘后执行）。
4. **`dbms_output.put_line` 在 dmq 里不显示任何输出**（`dbms_output.enable()` 亦然，实测）。
   它走的是客户端消息通道，JDBC `Statement.execute` 不读；别用它做验证，改用"写临时表 + 回查"或 `-e "select 表达式"`。
5. **`user_recyclebin` 也是输出之一**：drop 过的表可能仍躺在回收站（有的实例 `RECYCLEBIN_RETENTION=0` 故为空，别处未必）。
6. **`v$`/字典视图里的表名列名会随版本变**：同一个 `v$instance`，某些版本没有 `arch_mode`/`dsc_status`；
   `v$dmarch` 在 8.1.4.x 上不存在（改用 `v$archived_log`）；`sysprocedures` 在某些实例也不存在。
   查不到时报 `[-2106]/[-2111]`，先到 `dba_views`/`user_tab_columns` 里核对视图名与列名，别硬套别的版本的 SQL。
7. **`user_id < 100` 之类"看起来合理"的条件会查空**：达梦内置用户的 `user_id` 是 `50331648` 这种大数。

## 5. 错误码速查

| 错误码 | 含义 | 典型来源 |
|---|---|---|
| `-2007` | 语法分析出错 | 注释开头的块、块被错误切分 |
| `-2106` | 无效的表或视图名 | `select * from NO_SUCH_TABLE` |
| `-2111` | 无效的列名 | `v$database.open_mode`、`v$rlog.group_id` |
| `-2120` | 无效的变量名 | `v$instance.arch_mode` |
| `-2207` | 成员访问未解析 | `userenv('charset')`、`GROUP_CONCAT` |
| `-6602` | 违反唯一性/主键约束 | 重复主键 insert |
| `-3517` | 参数不兼容或不匹配（如 `call sp_tabledef('T')` 少传 schema） | `call sp_tabledef('PROBE_T1')` |
| `-836` | 参数不可修改（如新版构建禁止 `LENGTH_IN_CHAR=1`） | 建库参数配置 |
| `-2501` | 无效的游标 / 语句句柄 | 参考 |
| `-70028` | 创建 SOCKET 连接失败 | disql 密码引号坑；dmq 走 JDBC 不会遇到 |

## 6. 常用查询片段（直接可跑）

```sql
-- 表清单（当前 schema）
select table_name from user_tables where table_name like 'APP%' order by table_name;
-- 表结构
select column_name, data_type, data_length, nullable from user_tab_columns
 where table_name = 'SYS_USER' order by column_id;
-- 建表 DDL（主推：真换行、可直接执行）
select dbms_metadata.get_ddl('TABLE', 'SYS_USER', 'APP_SCHEMA') from dual;
-- 建表 DDL（备选：sp_tabledef 能出，但换行是字面量 \n，且必须带 schema，否则 [-3517]）
call sp_tabledef('APP_SCHEMA', 'SYS_USER');
-- 实例参数
select para_name, para_value from v$dm_ini
 where para_name in ('LENGTH_IN_CHAR','COMPATIBLE_MODE','MAX_SESSIONS','ENABLE_ENCRYPT','ARCH_INI');
-- 语义自检：字符集 1=UTF-8；大小写 0=不敏感
select unicode() as utf8, sf_get_case_sensitive_flag() as case_sensitive from dual;
-- 版本
select * from v$version;
select build_version, svr_version from v$instance;
-- 会话
select sess_id, user_name, clnt_ip, state from v$sessions;
-- 表空间
select name, type$, status$, to_char(total_size*8192/1024/1024,'999999.9') as total_mb from v$tablespace;
-- 执行计划
explain select count(*) from sys_user;
-- 临时对象残留检查（把 PROBE 换成你的前缀；0 行 = 干净）
select 'user_objects' src, object_type, object_name from user_objects where object_name like 'PROBE%'
union all select 'user_tables', 'TABLE', table_name from user_tables where table_name like 'PROBE%'
union all select 'user_views', 'VIEW', view_name from user_views where view_name like 'PROBE%'
union all select 'user_indexes', 'INDEX', index_name from user_indexes where index_name like 'PROBE%'
union all select 'user_constraints', 'CONS', constraint_name from user_constraints where constraint_name like 'PROBE%'
union all select 'user_sequences', 'SEQ', sequence_name from user_sequences where sequence_name like 'PROBE%'
union all select 'user_procedures', 'PROC', object_name from user_procedures where object_name like 'PROBE%'
union all select 'user_recyclebin', type, object_name from user_recyclebin;
-- 负向探针（应报 [-2106] 且退出码 1，才说明真删干净）
-- select * from PROBE_T1;
```

## 7. 环境与驱动

| 项 | 说明 |
|---|---|
| 客户端源码 | [`scripts/Dmq.java`](../scripts/Dmq.java)（Java 11+ 单文件；实测 Java 17） |
| 驱动 | `lib/DmJdbcDriver18.jar`（不入 git，用 [`scripts/fetch-driver.sh`](../scripts/fetch-driver.sh) 获取） |
| 驱动版本 | 实测 `8.1.3.140`（Maven Central `com.dameng:DmJdbcDriver18` 的 latest）；本地已有更高版本时可用 `DMQ_JAR` 指定 |
| 编译缓存 | `${DMQ_CACHE:-~/.cache/dmq}/Dmq.class`（源码或驱动更新后自动重编译） |
| 驱动兼容性 | 8.1.3.140 驱动连 8.1.4.80 服务端：DDL/DML/查询/PLSQL/存储过程/事务全部实测通过；要严格对齐可换同版本驱动 |
| 容器镜像提醒 | 达梦服务端镜像通常**只有服务端**，不含 `drivers/jdbc/*.jar`，别指望从容器里取驱动 |

## 8. 排错

| 现象 | 处理 |
|---|---|
| `dmq: 找不到达梦 JDBC 驱动` | 跑 `scripts/fetch-driver.sh`，或 `export DMQ_JAR=/path/to/DmJdbcDriver18.jar` |
| `dmq: 需要 JDK（javac）` | 装 JDK（如 `brew install openjdk@17`），确保 `javac` 在 PATH |
| `dmq: 找不到源码 .../Dmq.java` | 启动器必须与 `Dmq.java` 同目录；仓库整体搬走后重跑 `install.sh` |
| 中文输出乱码 | 启动器已带 `-Dfile.encoding=UTF-8`；若终端仍乱码，确认脚本文件本身是 UTF-8 |
| 连不上 / 超时 | 先 `nc -vz HOST 5236` 探端口；JDBC URL 形如 `jdbc:dm://HOST:PORT`，不要带 schema |
| 报错但只看得到截断的 SQL | 加 `--dump` 打印完整语句（失败语句在输出里默认截断到 160 字符） |

## 9. 内部实现要点（要改源码时看）

- `splitSql()`：状态机（单引号 / 双引号 / 行注释 / 块注释 / 块模式）→ `List<String>`；
  `startsBlock()` 判断语句是否为 PL/SQL 块；`onlyComments()` 让块探测跳过前导注释。
- `stripLeadingComments()`：执行前剥掉每条语句最前面的注释（规避 §4 坑 1）。
- `runOne()`：`Statement.execute()` → 有结果集就渲染表格，否则打印影响行数；
  首关键字在 DDL 集合里且影响行数为 0 时打印"语句执行成功"。
- `printRs()`：列名/数据算显示宽度（CJK 计 2 列）、`NULL` 显式打印、`byte[]` 打十六进制、`Clob` 截断 4000 字符。
- `--tx` 用 `Connection.setAutoCommit(false)`；每条失败即 `rollback()` 并 `System.exit(1)`。
- 加新开关：在 `main()` 的参数 `switch` 里加一个 `case`，再在 `usage()` 里补一行。
