package minidb.exec;

import minidb.common.MiniDbException;
import minidb.common.Rid;
import minidb.storage.Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Phase 0 索引维护回归：失败的 DML 不污染已有索引，VarTable 迁移搬移索引条目。 */
class IndexMaintenanceTest {
    @TempDir
    Path dir;

    private Database db;
    private Executor ex;

    @BeforeEach
    void setUp() {
        db = Database.open(dir.resolve("t.db"), 128);
        ex = new Executor(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private Executor.Result q(String sql) {
        return ex.execute(sql);
    }

    @Test
    void failedUniqueInsertKeepsExistingIndexEntry() {
        q("CREATE TABLE t (id INT, v INT)");
        q("CREATE UNIQUE INDEX idx_v ON t(v)");
        q("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)");
        Rid before = db.getIndex("idx_v").search(10);
        assertNotNull(before);

        assertThrows(MiniDbException.class, () -> q("INSERT INTO t VALUES (4, 10)"));

        assertEquals(3, (int) q("SELECT COUNT(*) FROM t").rows().get(0)[0]);
        assertEquals(before, db.getIndex("idx_v").search(10),
                "被拒绝的重复插入不能删掉原有行的索引项");
        Executor.Result viaIndex = q("SELECT id FROM t WHERE v = 10");
        assertEquals(1, viaIndex.rowCount());
        assertEquals(1, viaIndex.rows().get(0)[0]);
    }

    @Test
    void failedUniqueUpdateLeavesRowAndIndexUntouched() {
        q("CREATE TABLE t (id INT, v INT)");
        q("CREATE UNIQUE INDEX idx_v ON t(v)");
        q("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)");
        Rid rid10 = db.getIndex("idx_v").search(10);
        Rid rid20 = db.getIndex("idx_v").search(20);
        assertNotNull(rid10);
        assertNotNull(rid20);

        assertThrows(MiniDbException.class, () -> q("UPDATE t SET v = 20 WHERE id = 1"));

        Object[] row = q("SELECT id, v FROM t WHERE id = 1").rows().get(0);
        assertEquals(10, row[1], "失败的更新不能把行改成重复值");
        assertEquals(rid10, db.getIndex("idx_v").search(10), "旧值索引项必须保持");
        assertEquals(rid20, db.getIndex("idx_v").search(20), "另一行的索引项不能被覆盖");
        assertEquals(1, q("SELECT id FROM t WHERE v = 10").rowCount());
        assertEquals(1, q("SELECT id FROM t WHERE v = 20").rowCount());
    }

    @Test
    void varTableRowMigrationKeepsIndexConsistent() {
        q("CREATE TABLE t (id INT, note VARCHAR(100))");
        q("CREATE UNIQUE INDEX idx_id ON t(id)");
        q("INSERT INTO t VALUES " + rows(40));

        // 把 note 改长触发 VarTable 迁移；索引列 id 不变
        q("UPDATE t SET note = '" + "y".repeat(90) + "' WHERE id = 5");

        Executor.Result r = q("SELECT id, note FROM t WHERE id = 5");
        assertEquals(1, r.rowCount(), "迁移后按索引列仍应查到该行");
        assertEquals(5, r.rows().get(0)[0]);
        assertEquals("y".repeat(90), r.rows().get(0)[1]);
        assertNotNull(db.getIndex("idx_id").search(5));
    }

    @Test
    void varTableRowMigrationKeepsNonUniqueCompositeIndexConsistent() {
        q("CREATE TABLE t (id INT, grade INT, note VARCHAR(100))");
        q("CREATE INDEX idx_grade ON t(grade)");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            if (i > 1) sb.append(", ");
            sb.append("(").append(i).append(", 1, 'pad").append(i).append("-")
                    .append("x".repeat(60)).append("')");
        }
        q("INSERT INTO t VALUES " + sb);

        q("UPDATE t SET note = '" + "y".repeat(90) + "' WHERE id = 5");

        Executor.Result r = q("SELECT id FROM t WHERE grade = 1");
        assertEquals(40, r.rowCount(), "迁移后复合索引仍应覆盖全部 40 行");
        assertTrue(r.rows().stream().anyMatch(row -> Integer.valueOf(5).equals(row[0])));
    }

    private static String rows(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            if (i > 1) sb.append(", ");
            sb.append("(").append(i).append(", 'pad").append(i).append("-")
                    .append("x".repeat(60)).append("')");
        }
        return sb.toString();
    }
}
