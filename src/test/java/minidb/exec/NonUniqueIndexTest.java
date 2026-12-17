package minidb.exec;

import minidb.common.MiniDbException;
import minidb.common.Rid;
import minidb.storage.Database;
import minidb.storage.IndexMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Phase 1 非唯一索引：复合键 LONG/STRING、范围边界、DML 维护、落盘重开与崩溃恢复。 */
class NonUniqueIndexTest {
    @TempDir
    Path dir;

    private static List<Integer> ints(Executor.Result r, int col) {
        List<Integer> out = new ArrayList<>();
        for (Object[] row : r.rows()) out.add(((Number) row[col]).intValue());
        Collections.sort(out);
        return out;
    }

    private static List<String> strs(Executor.Result r, int col) {
        List<String> out = new ArrayList<>();
        for (Object[] row : r.rows()) out.add((String) row[col]);
        Collections.sort(out);
        return out;
    }

    @Test
    void nonUniqueIntegerIndexAllowsDuplicatesAndMaintainsAcrossDml() {
        try (Database db = Database.open(dir.resolve("a.db"), 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (id INT, k INT)");
            ex.execute("CREATE INDEX idx_k ON t(k)");
            StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
            for (int i = 1; i <= 60; i++) {
                if (i > 1) sb.append(", ");
                sb.append("(").append(i).append(", ").append(i % 3).append(")");
            }
            ex.execute(sb.toString());

            IndexMeta meta = db.indexesFor("t").get(0).meta();
            assertFalse(meta.unique(), "CREATE INDEX 默认非唯一");
            assertTrue(ex.explain("SELECT * FROM t WHERE k = 0").contains("IndexScan"));

            assertEquals(20, ex.execute("SELECT id FROM t WHERE k = 0").rowCount());
            assertEquals(20, ex.execute("SELECT id FROM t WHERE k = 1").rowCount());
            assertEquals(20, ex.execute("SELECT id FROM t WHERE k = 2").rowCount());

            ex.execute("UPDATE t SET k = 0 WHERE id = 2"); // 1 → 0
            ex.execute("DELETE FROM t WHERE id = 3");      // 0 少一行
            ex.execute("INSERT INTO t VALUES (100, 0)");   // 0 多一行
            assertEquals(21, ex.execute("SELECT id FROM t WHERE k = 0").rowCount());
            assertEquals(20, ex.execute("SELECT id FROM t WHERE k = 1").rowCount());
            assertEquals(19, ex.execute("SELECT id FROM t WHERE k = 2").rowCount());
            assertTrue(ex.execute("SELECT id FROM t WHERE k = 0").rows().stream()
                    .anyMatch(r -> Integer.valueOf(100).equals(r[0])));
        }
    }

    @Test
    void nonUniqueLongRangeBoundsMatchAllOperators() {
        try (Database db = Database.open(dir.resolve("b.db"), 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (id INT, v INT)");
            StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
            // 100 行，v 取 -5..4 各 10 行（含重复值）
            for (int i = 0; i < 100; i++) {
                if (i > 0) sb.append(", ");
                sb.append("(").append(i).append(", ").append(i % 10 - 5).append(")");
            }
            ex.execute(sb.toString());
            ex.execute("CREATE INDEX idx_v ON t(v)");

            assertTrue(ex.explain("SELECT * FROM t WHERE v = 0").contains("IndexScan"));
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v = 0").rowCount());
            assertEquals(30, ex.execute("SELECT id FROM t WHERE v > 1").rowCount());
            assertEquals(40, ex.execute("SELECT id FROM t WHERE v >= 1").rowCount());
            assertEquals(40, ex.execute("SELECT id FROM t WHERE v < -1").rowCount());
            assertEquals(50, ex.execute("SELECT id FROM t WHERE v <= -1").rowCount());
            assertEquals(20, ex.execute("SELECT id FROM t WHERE v >= 0 AND v <= 1").rowCount());
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v > 0 AND v < 2").rowCount());
            // 最值端点
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v = -5").rowCount());
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v = 4").rowCount());
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v > 3").rowCount());
            assertEquals(10, ex.execute("SELECT id FROM t WHERE v < -4").rowCount());
        }
    }

    @Test
    void nonUniqueIndexPersistsAcrossReopen() {
        Path f = dir.resolve("c.db");
        try (Database db = Database.open(f, 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (id INT, k INT)");
            ex.execute("CREATE INDEX idx_k ON t(k)");
            ex.execute("INSERT INTO t VALUES (1, 7), (2, 7), (3, 8), (4, 7), (5, 9)");
        }
        try (Database db = Database.open(f, 128)) {
            Executor ex = new Executor(db);
            IndexMeta meta = db.indexesFor("t").get(0).meta();
            assertFalse(meta.unique());
            assertEquals(5, db.getIndex("idx_k").stats().totalKeys());
            assertEquals(3, ex.execute("SELECT id FROM t WHERE k = 7").rowCount());
            assertEquals(1, ex.execute("SELECT id FROM t WHERE k = 8").rowCount());
            assertEquals(0, ex.execute("SELECT id FROM t WHERE k = 10").rowCount());
        }
    }

    @Test
    void stringNonUniqueIndexHandlesPrefixesDuplicatesAndBounds() {
        try (Database db = Database.open(dir.resolve("d.db"), 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (id INT, s VARCHAR(30))");
            ex.execute("CREATE INDEX idx_s ON t(s)");
            // 含前缀值、重复值、空串、中文
            ex.execute("INSERT INTO t VALUES (1, 'ab'), (2, 'ab'), (3, 'abc'), (4, 'ab '), "
                    + "(5, 'b'), (6, ''), (7, '张'), (8, 'ab'), (9, 'abd'), (10, 'a')");
            assertTrue(ex.explain("SELECT * FROM t WHERE s = 'ab'").contains("IndexScan"));
            assertEquals(3, ex.execute("SELECT id FROM t WHERE s = 'ab'").rowCount());
            // 前缀：'ab' 的所有行必须排在 'abc' 之前且不混入 'abc'
            assertEquals(List.of("", "a", "ab", "ab", "ab", "ab ", "abc", "abd", "b", "张"),
                    strs(ex.execute("SELECT s FROM t"), 0));
            assertEquals(4, ex.execute("SELECT id FROM t WHERE s >= 'ab' AND s < 'abc'").rowCount());
            assertEquals(2, ex.execute("SELECT id FROM t WHERE s > 'ab' AND s <= 'abc'").rowCount());
            assertEquals(1, ex.execute("SELECT id FROM t WHERE s < 'a'").rowCount());
            assertEquals(3, ex.execute("SELECT id FROM t WHERE s > 'abc'").rowCount());
        }
    }

    @Test
    void stringNonUniqueRejectsNulAtInsertAndOverlongColumnAtCreate() {
        try (Database db = Database.open(dir.resolve("e.db"), 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (s VARCHAR(20))");
            ex.execute("CREATE INDEX idx_s ON t(s)");
            assertThrows(MiniDbException.class,
                    () -> ex.insertRow("t", new Object[]{"a\0b"}, null), "非唯一字符串索引禁止 NUL 值");

            ex.execute("CREATE TABLE too_long (s VARCHAR(247))");
            MiniDbException e = assertThrows(MiniDbException.class,
                    () -> ex.execute("CREATE INDEX idx_too ON too_long(s)"));
            assertTrue(e.getMessage().contains("246"), e.getMessage());

            // 唯一索引仍允许 247..255 字节声明长度
            ex.execute("CREATE TABLE uq (s VARCHAR(255))");
            ex.execute("CREATE UNIQUE INDEX idx_uq ON uq(s)");
            ex.execute("INSERT INTO uq VALUES ('" + "x".repeat(255) + "')");
            assertEquals(1, ex.execute("SELECT s FROM uq").rowCount());
        }
    }

    @Test
    void leftJoinPushesPredicateOnlyForPreservedSide() {
        try (Database db = Database.open(dir.resolve("lj.db"), 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE p (id INT, k INT)");
            ex.execute("CREATE TABLE c (id INT, name VARCHAR(20))");
            ex.execute("CREATE INDEX idx_p_k ON p(k)");
            StringBuilder sb = new StringBuilder("INSERT INTO p VALUES ");
            for (int i = 0; i < 200; i++) {
                if (i > 0) sb.append(", ");
                sb.append("(").append(i).append(", ").append(i % 10).append(")");
            }
            ex.execute(sb.toString());
            ex.execute("INSERT INTO c VALUES (1, 'x'), (2, 'y')");

            String leftPlan = ex.explain(
                    "SELECT p.id FROM p LEFT JOIN c ON p.k = c.id WHERE p.k = 7");
            assertTrue(leftPlan.contains("IndexScan(p)"), leftPlan);
            assertEquals(20, ex.execute(
                    "SELECT p.id FROM p LEFT JOIN c ON p.k = c.id WHERE p.k = 7").rowCount());

            // 右表谓词属于空扩边，必须留在 join 后过滤
            String rightPlan = ex.explain(
                    "SELECT p.id FROM p LEFT JOIN c ON p.k = c.id WHERE p.k = 7 AND c.name = 'x'");
            assertTrue(rightPlan.contains("FilterExec"), rightPlan);
            assertEquals(0, ex.execute(
                    "SELECT p.id FROM p LEFT JOIN c ON p.k = c.id WHERE p.k = 7 AND c.name = 'x'").rowCount());
            assertEquals(20, ex.execute(
                    "SELECT p.id FROM p LEFT JOIN c ON p.k = c.id WHERE p.k = 1 AND c.name = 'x'").rowCount());
        }
    }

    @Test
    void indexRootSplitPersistsAcrossReopen() {
        Path f = dir.resolve("root.db");
        try (Database db = Database.open(f, 128)) {
            Executor ex = new Executor(db);
            ex.execute("CREATE TABLE t (id INT, k INT)");
            ex.execute("CREATE UNIQUE INDEX idx_id ON t(id)");
            ex.execute("CREATE INDEX idx_k ON t(k)");
            StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
            for (int i = 0; i < 600; i++) {
                if (i > 0) sb.append(", ");
                sb.append("(").append(i).append(", ").append(i % 10).append(")");
            }
            ex.execute(sb.toString()); // 触发 B+ 树根分裂
            assertEquals(600, db.getIndex("idx_id").stats().totalKeys());
            assertEquals(600, db.getIndex("idx_k").stats().totalKeys());
        }
        try (Database db = Database.open(f, 128)) {
            Executor ex = new Executor(db);
            assertEquals(600, db.getIndex("idx_id").stats().totalKeys(),
                    "根分裂后的新 rootPage 必须持久化");
            assertEquals(600, db.getIndex("idx_k").stats().totalKeys());
            assertEquals(1, (int) ex.execute("SELECT COUNT(*) FROM t WHERE id = 599").rows().get(0)[0]);
            assertEquals(60, ex.execute("SELECT id FROM t WHERE k = 7").rowCount());
        }
    }

    @Test
    void crashRecoveryRebuildsNonUniqueIndexWithDuplicates() {
        Path f = dir.resolve("f.db");
        Database db = Database.open(f, 64);
        Executor ex = new Executor(db);
        ex.execute("CREATE TABLE t (id INT, k INT)");
        ex.execute("CREATE INDEX idx_k ON t(k)");
        // 已提交：300 行，k=i%3 各 100 行；多行 INSERT 会触发索引根分裂
        StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");
        for (int i = 1; i <= 300; i++) {
            if (i > 1) sb.append(", ");
            sb.append("(").append(i).append(", ").append(i % 3).append(")");
        }
        ex.execute(sb.toString());
        // 未提交：再插 6 行（同样重复 k），断电后必须被 undo 且索引不留残项
        var tx = ex.begin(minidb.txn.TxnSession.Isolation.READ_COMMITTED);
        for (int i = 1000; i < 1006; i++) {
            ex.execute("INSERT INTO t VALUES (" + i + ", " + (i % 3) + ")", tx);
        }
        db.crash();

        try (Database db2 = Database.open(f, 64)) {
            Executor ex2 = new Executor(db2);
            assertEquals(false, db2.indexesFor("t").get(0).meta().unique());
            assertEquals(300, (int) ex2.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]);
            assertEquals(100, ex2.execute("SELECT id FROM t WHERE k = 0").rowCount());
            assertEquals(100, ex2.execute("SELECT id FROM t WHERE k = 1").rowCount());
            assertEquals(100, ex2.execute("SELECT id FROM t WHERE k = 2").rowCount());
            assertEquals(0, ex2.execute("SELECT id FROM t WHERE id >= 1000").rowCount());
        }
    }
}
