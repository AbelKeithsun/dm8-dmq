// dmq —— 基于达梦 JDBC 驱动的本地命令行客户端（macOS 原生，替代 disql）
//
// 为什么需要它：达梦不提供 macOS 版 disql（只有 Windows/Linux），
// 而 JDBC 协议与 disql 完全同源，能够执行 DDL / DML / 查询 / 存储过程 / 匿名块。
//
// 用法：
//   dmq -d db.example.com:5236 -u APP_USER -p 'PWD' -e "select 1 from dual;"
//   dmq -f script.sql            # 按 ; 切分逐条执行（含 / 终止的 PL/SQL 块）
//   echo "select ...;" | dmq     # 标准输入
//   dmq --tx -f load.sql         # 关闭自动提交，结束时统一 commit（出错 rollback）
//   dmq -o out.txt -e "..."      # 结果同时落文件（类 spool）
//
// 连接参数可用环境变量：DM_DSN / DM_USER / DM_PASSWORD
//
// 与 disql 的差异（重要）：
//   1) JDBC 默认 autoCommit=true —— 写完即落库；disql 默认 OFF（但退出时提交）。
//      要"先看再提交"用 --tx。
//   2) desc / spool / set / show 是 disql 的客户端元命令，JDBC 里没有：
//      desc t     → select column_name,data_type,data_length,nullable from user_tab_columns where table_name='T'
//      spool f    → dmq -o f
//      start a.sql→ dmq -f a.sql
//   3) 退出码真实：SQL 报错返回 1 并打印 [-错误码]，比 disql 脚本模式（恒 0）可靠。
//   4) DDL 在达梦里隐式提交，不受 --tx 保护（与 Oracle 一致）。

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

public class Dmq {

    static boolean autoCommit = true;
    static boolean showHeader = true;
    static boolean dump = false;
    static String outFile = null;
    static PrintStream sink = System.out;

    static final Set<String> DDL = new HashSet<>(Arrays.asList(
            "create", "drop", "alter", "truncate", "grant", "revoke", "comment",
            "audit", "noaudit", "reorganize", "analyze", "vacuum"));

    public static void main(String[] argv) {
        String dsn = env("DM_DSN", "");
        String user = env("DM_USER", "");
        String pass = env("DM_PASSWORD", "");
        List<String> chunks = new ArrayList<>();   // 每个 -e / 位置参数各成一段，段与段之间不拼接
        String file = null;

        try {
            for (int i = 0; i < argv.length; i++) {
                String a = argv[i];
                switch (a) {
                    case "-d": dsn = argv[++i]; break;
                    case "-u": user = argv[++i]; break;
                    case "-p": pass = argv[++i]; break;
                    case "-e": chunks.add(argv[++i]); break;
                    case "-f": file = argv[++i]; break;
                    case "-o": outFile = argv[++i]; break;
                    case "--tx": autoCommit = false; break;
                    case "--no-header": showHeader = false; break;
                    case "--dump": dump = true; break;
                    case "-h": case "--help": usage(); return;
                    default:
                        if (a.startsWith("-")) die("未知参数：" + a + "（-h 看用法）");
                        chunks.add(a);
                }
            }
            if (dsn.isEmpty()) die("缺少 -d host:port（或用 DM_DSN）");
            if (user.isEmpty()) die("缺少 -u 用户名（或用 DM_USER）");
            if (pass.isEmpty()) die("缺少 -p 密码（或用 DM_PASSWORD）");

            // 待切分的输入段：-f 或 -e/位置参数（每段独立切分）或标准输入
            List<String> sources = new ArrayList<>();
            if (file != null) {
                if (!chunks.isEmpty()) die("-f 与 -e 不能同时用");
                sources.add(new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8));
            } else if (!chunks.isEmpty()) {
                sources.addAll(chunks);
            } else if (System.console() == null) {
                // 无 -e/-f：从标准输入读（管道 / 重定向）。交互式 TTY 下直接给用法。
                sources.add(readAll(System.in));
            }
            boolean anyInput = false;
            for (String src : sources) if (src != null && !src.trim().isEmpty()) anyInput = true;
            if (!anyInput) { usage(); return; }

            PrintStream fileOut = null;
            if (outFile != null) {
                fileOut = new PrintStream(new FileOutputStream(outFile), true, "UTF-8");
                final PrintStream fo = fileOut;
                sink = new PrintStream(new OutputStream() {
                    public void write(int b) { System.out.write(b); fo.write(b); }
                    public void write(byte[] b, int o, int l) { System.out.write(b, o, l); fo.write(b, o, l); }
                    public void flush() { System.out.flush(); fo.flush(); }
                }, true, "UTF-8");
            }

            // 每段独立切分：这样 `-e "select 1 from dual" -e "select 2 from dual"` 不会被拼成一条
            List<String> cleaned = new ArrayList<>();
            for (String src : sources) {
                if (src == null || src.trim().isEmpty()) continue;
                for (String st : splitSql(src)) {
                    String c0 = stripLeadingComments(st);
                    if (!c0.isEmpty()) cleaned.add(c0);   // 纯注释的片段直接丢弃
                }
            }
            List<String> stmts = cleaned;
            if (stmts.isEmpty()) { System.out.println("没有可执行的语句（只有注释）。"); return; }

            Class.forName("dm.jdbc.driver.DmDriver");
            long t0 = System.currentTimeMillis();
            try (Connection conn = DriverManager.getConnection("jdbc:dm://" + dsn, user, pass)) {
                conn.setAutoCommit(autoCommit);
                sink.printf("已连接 %s（%s@%s），%d 条语句%n", conn.getMetaData().getDatabaseProductVersion(),
                        user, dsn, stmts.size());
                int ok = 0;
                for (String s : stmts) {
                    if (dump) sink.println("---- SQL ----\n" + s.replace("\n", "\\n\n") + "\n-------------");
                    try (Statement st = conn.createStatement()) {
                        runOne(st, s);
                        ok++;
                    } catch (SQLException e) {
                        if (!autoCommit) conn.rollback();
                        int code = e.getErrorCode();
                        sink.printf("%n[%s]: %s%n", code > 0 ? "-" + code : String.valueOf(code), e.getMessage());
                        sink.printf("失败语句：%s%n", oneLine(s));
                        if (!autoCommit) sink.println("（已回滚本次事务）");
                        exit(1);
                    }
                }
                if (!autoCommit) { conn.commit(); sink.println("已提交事务（--tx）"); }
                sink.printf("%n完成：%d/%d 条，用时 %d ms%n", ok, stmts.size(), System.currentTimeMillis() - t0);
            } finally {
                if (fileOut != null) fileOut.close();
            }
        } catch (Exception e) {
            die(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    static void runOne(Statement st, String sql) throws SQLException {
        long t = System.currentTimeMillis();
        boolean hasRs = st.execute(sql);
        long ms = System.currentTimeMillis() - t;
        if (hasRs) {
            try (ResultSet rs = st.getResultSet()) {
                int n = printRs(rs);
                sink.printf("(%d 行，%d ms)%n%n", n, ms);
            }
            while (st.getMoreResults() || st.getUpdateCount() != -1) { /* 丢弃额外结果集 */ }
        } else {
            int n = st.getUpdateCount();
            String kw = keyword(sql);
            if (n <= 0 && DDL.contains(kw)) sink.printf("语句执行成功（%s，%d ms）%n", kw.toUpperCase(), ms);
            else sink.printf("影响行数：%d（%d ms）%n", Math.max(n, 0), ms);
        }
    }

    static int printRs(ResultSet rs) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int cols = md.getColumnCount();
        String[] head = new String[cols];
        List<String[]> rows = new ArrayList<>();
        for (int i = 1; i <= cols; i++) {
            String label = md.getColumnLabel(i);
            head[i - 1] = (label == null || label.isEmpty()) ? md.getColumnName(i) : label;
        }
        while (rs.next()) {
            String[] row = new String[cols];
            for (int i = 1; i <= cols; i++) {
                Object v = rs.getObject(i);
                if (v == null) row[i - 1] = "NULL";
                else if (v instanceof byte[]) row[i - 1] = "0x" + hex((byte[]) v);
                else if (v instanceof Clob) row[i - 1] = clob((Clob) v);
                else row[i - 1] = String.valueOf(v).replace("\n", "\\n");
            }
            rows.add(row);
        }
        int[] w = new int[cols];
        for (int i = 0; i < cols; i++) w[i] = width(head[i]);
        for (String[] r : rows) for (int i = 0; i < cols; i++) w[i] = Math.max(w[i], width(r[i]));
        if (showHeader) {
            StringBuilder a = new StringBuilder(), b = new StringBuilder();
            for (int i = 0; i < cols; i++) {
                a.append(pad(head[i], w[i]));
                b.append(rep('-', w[i]));
                if (i < cols - 1) { a.append("  "); b.append("--"); }
            }
            sink.println(a);
            sink.println(b);
        }
        for (String[] r : rows) {
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < cols; i++) { s.append(pad(r[i], w[i])); if (i < cols - 1) s.append("  "); }
            sink.println(s);
        }
        return rows.size();
    }

    // ---------- 工具 ----------

    static List<String> splitSql(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0, n = text.length();
        boolean inS = false, inD = false, inLine = false, inBlock = false, blockMode = false;
        while (i < n) {
            char c = text.charAt(i);
            char c2 = (i + 1 < n) ? text.charAt(i + 1) : '\0';
            if (inLine) { if (c == '\n') inLine = false; cur.append(c); i++; continue; }
            if (inBlock) { if (c == '*' && c2 == '/') { inBlock = false; cur.append("*/"); i += 2; continue; } cur.append(c); i++; continue; }
            if (inS) { cur.append(c); if (c == '\'') { if (c2 == '\'') { cur.append(c2); i += 2; continue; } inS = false; } i++; continue; }
            if (inD) { cur.append(c); if (c == '"') { if (c2 == '"') { cur.append(c2); i += 2; continue; } inD = false; } i++; continue; }
            // 语句起始处（跳过前导注释）探测是否 PL/SQL 块（begin/declare/procedure…），块内不按 ; 切分
            if (!blockMode && c != '/' && !Character.isWhitespace(c) && onlyComments(cur)) {
                blockMode = startsBlock(text.substring(i));
            }
            if (c == '-' && c2 == '-') { inLine = true; cur.append("--"); i += 2; continue; }
            if (c == '/' && c2 == '*') { inBlock = true; cur.append("/*"); i += 2; continue; }
            // 独立成行的 / ：PL/SQL 块终止符（disql 习惯）
            if (c == '/' && (c2 == '\n' || c2 == '\r' || i + 1 >= n)) {
                String s = cur.toString().trim();
                if (blockMode && !s.isEmpty()) { out.add(s); cur.setLength(0); }
                blockMode = false; i++; continue;
            }
            if (c == ';') {
                cur.append(c); i++;
                if (!blockMode) {
                    String s = cur.toString().trim();
                    if (!s.isEmpty()) out.add(s);
                    cur.setLength(0);
                } else if (blockComplete(cur)) {   // 块已配平（末尾是 end / end 标识符）→ 就地收尾
                    out.add(cur.toString().trim());
                    cur.setLength(0); blockMode = false;
                }
                continue;
            }
            if (c == '\'') { inS = true; cur.append(c); i++; continue; }
            if (c == '"') { inD = true; cur.append(c); i++; continue; }
            cur.append(c); i++;
        }
        String s = cur.toString().trim();
        if (!s.isEmpty()) out.add(s);
        return out;
    }

    /** cur 里到目前为止是否只有空白与注释（用于判断"语句还没真正开始"） */
    static boolean onlyComments(CharSequence cs) {
        String s = cs.toString();
        int i = 0;
        while (true) {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            if (s.startsWith("--", i)) { int nl = s.indexOf('\n', i); if (nl < 0) return true; i = nl + 1; continue; }
            if (s.startsWith("/*", i)) { int e = s.indexOf("*/", i + 2); if (e < 0) return true; i = e + 2; continue; }
            return i >= s.length();
        }
    }

    /** 块模式下判断块是否已经配平收尾：末两个有效 token 是 end 或 end <标识符>，
     *  且 begin/case 与 end（不含 end if / end loop）数量配平。
     *  这样"块后面直接跟另一条语句、忘了写 /"也能正确切开（见技能铁律 2）。 */
    static boolean blockComplete(CharSequence cs) {
        List<String> t = new ArrayList<>();
        String s = cs.toString();
        int i = 0, n = s.length();
        boolean inS = false, inD = false, inLine = false, inB = false;
        while (i < n) {
            char c = s.charAt(i), c2 = (i + 1 < n) ? s.charAt(i + 1) : '\0';
            if (inLine) { if (c == '\n') inLine = false; i++; continue; }
            if (inB) { if (c == '*' && c2 == '/') { inB = false; i += 2; continue; } i++; continue; }
            if (inS) { if (c == '\'') { if (c2 == '\'') { i += 2; continue; } inS = false; } i++; continue; }
            if (inD) { if (c == '"') { if (c2 == '"') { i += 2; continue; } inD = false; } i++; continue; }
            if (c == '-' && c2 == '-') { inLine = true; i += 2; continue; }
            if (c == '/' && c2 == '*') { inB = true; i += 2; continue; }
            if (c == '\'') { inS = true; i++; continue; }
            if (c == '"') { inD = true; i++; continue; }
            if (Character.isLetter(c) || c == '_') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_' || s.charAt(j) == '$')) j++;
                t.add(s.substring(i, j).toLowerCase());
                i = j; continue;
            }
            i++;
        }
        int m = t.size();
        if (m == 0) return false;
        String last = t.get(m - 1);
        String prev = (m >= 2) ? t.get(m - 2) : "";
        boolean tail = last.equals("end")
                || (prev.equals("end") && !last.equals("if") && !last.equals("loop"));
        if (!tail) return false;
        int depth = 0;
        for (int k = 0; k < m; k++) {
            String tk = t.get(k);
            String before = (k > 0) ? t.get(k - 1) : "";
            String after = (k + 1 < m) ? t.get(k + 1) : "";
            if (tk.equals("begin")) depth++;
            else if (tk.equals("case")) { if (!before.equals("end")) depth++; }
            else if (tk.equals("end")) { if (!after.equals("if") && !after.equals("loop")) depth--; }
        }
        return depth == 0;
    }

    /** 去掉语句最前面的注释行 —— 达梦服务端对「以 -- 注释开头的 PL/SQL 语句」会误报 [-2007]，
     *  disql 客户端本来就是先剥注释再发，这里做同样的事。只剥开头，逻辑中段的注释保持不动。 */
    static String stripLeadingComments(String s) {
        int i = 0;
        while (true) {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            if (s.startsWith("--", i)) {
                int nl = s.indexOf('\n', i);
                if (nl < 0) return s.substring(s.length());   // 整条都是注释
                i = nl + 1;
                continue;
            }
            if (s.startsWith("/*", i)) {
                int end = s.indexOf("*/", i + 2);
                if (end < 0) return s.substring(s.length());
                i = end + 2;
                continue;
            }
            break;
        }
        return s.substring(i).trim();
    }

    /** 判断一段以 stmt 开头的 SQL 是否是 PL/SQL 块（需以 / 或 EOF 结束，内部 ; 不算分隔） */
    static boolean startsBlock(String stmt) {
        String head = stmt.length() > 200 ? stmt.substring(0, 200) : stmt;
        String t = head.replaceAll("(?s)^\\s*(--[^\\n]*\\n|/\\*.*?\\*/\\s*)*", "").toLowerCase();
        if (t.startsWith("begin") || t.startsWith("declare")) return true;
        return t.matches("(?s)create\\s+(or\\s+replace\\s+)?(procedure|function|trigger|package|type|java).*");
    }

    static String keyword(String sql) {
        int i = 0;
        while (i < sql.length() && (Character.isWhitespace(sql.charAt(i)) || sql.charAt(i) == '(')) i++;
        int j = i;
        while (j < sql.length() && Character.isLetter(sql.charAt(j))) j++;
        return sql.substring(i, j).toLowerCase();
    }

    static String oneLine(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 160 ? t.substring(0, 157) + "..." : t;
    }

    static int width(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            w += (c >= 0x1100 && (c <= 0x115F || (c >= 0x2E80 && c <= 0xA4CF) || (c >= 0xAC00 && c <= 0xD7A3)
                    || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0xFE30 && c <= 0xFE6F) || (c >= 0xFF00 && c <= 0xFF60)
                    || (c >= 0xFFE0 && c <= 0xFFE6))) ? 2 : 1;
        }
        return w;
    }

    static String pad(String s, int w) {
        int d = w - width(s);
        return d <= 0 ? s : s + rep(' ', d);
    }

    static String rep(char c, int n) { char[] a = new char[Math.max(n, 0)]; Arrays.fill(a, c); return new String(a); }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(b.length, 32); i++) s.append(String.format("%02X", b[i]));
        if (b.length > 32) s.append("...");
        return s.toString();
    }

    static String clob(Clob c) throws SQLException {
        long len = c.length();
        String s = c.getSubString(1, (int) Math.min(len, 4000));
        return len > 4000 ? s + "..." : s;
    }

    static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static String env(String k, String d) { String v = System.getenv(k); return (v == null || v.isEmpty()) ? d : v; }

    static void usage() {
        System.out.println("dmq —— 达梦 DM8 本地 JDBC 命令行客户端");
        System.out.println("用法：");
        System.out.println("  dmq -d HOST:PORT -u USER -p PWD -e \"SQL\"   # 直接执行");
        System.out.println("  dmq -f script.sql                          # 执行脚本（按 ; 切分）");
        System.out.println("  echo \"select 1 from dual;\" | dmq            # 标准输入");
        System.out.println("选项：-o 文件（结果落盘）  --tx（手工事务，末尾 commit）");
        System.out.println("      --no-header（只出数据）  --dump（打印每条最终 SQL，调试脚本切分用）");
        System.out.println("连接：-d HOST:PORT -u USER -p PWD，或环境变量 DM_DSN / DM_USER / DM_PASSWORD");
        System.out.println("其它环境变量：DMQ_JAR（指定达梦 JDBC 驱动）  DMQ_CACHE（编译缓存目录）");
    }

    static void die(String msg) { System.err.println("dmq: " + msg); exit(2); }

    static void exit(int code) { System.out.flush(); System.err.flush(); System.exit(code); }
}
