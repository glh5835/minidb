package minidb.storage;

import minidb.btree.BPlusTree;
import minidb.common.MiniDbException;
import minidb.common.Rid;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 索引键统一编码门面：
 *  - 唯一索引：沿用 value 单键（LONG 8 字节 / STRING UTF-8），重复键由 B+ 树精确拒绝；
 *  - 非唯一索引：复合键 (value, rid)。LONG = encodeLong(v) || encodeLong(packRid)（16 字节）；
 *    STRING = UTF-8(v) || 0x00 || encodeLong(packRid)（值禁 U+0000，UTF-8 上限 246 字节）。
 * NULL 列值不入索引（各操作为 no-op）。Executor 的 DML 维护点与 Recovery 的索引回补共用，
 * 防止两处编码漂移。
 */
public final class IndexKeys {
    private IndexKeys() {}

    /** 非唯一 STRING 索引值部分的 UTF-8 字节上限：255 - 1（哨兵）- 8（RID）。 */
    public static final int MAX_STRING_VALUE_BYTES_NONUNIQUE = BPlusTree.MAX_KEY_BYTES - 1 - 8;

    public static int maxStringValueBytes(boolean unique) {
        return unique ? BPlusTree.MAX_KEY_BYTES : MAX_STRING_VALUE_BYTES_NONUNIQUE;
    }

    private static RuntimeException badKey(Object v) {
        return new MiniDbException(MiniDbException.Code.BTREE,
                "索引键类型错误: " + (v == null ? "null" : v.getClass().getSimpleName()));
    }

    /** 校验列值能否编码进该索引（超长 / 非唯一字符串含 NUL / 类型错误）。 */
    public static void validate(IndexMeta meta, Object v) {
        if (v == null) return;
        if (meta.isString()) {
            String s = v.toString();
            if (!meta.unique() && s.indexOf('\0') >= 0)
                throw new MiniDbException(MiniDbException.Code.BTREE,
                        "非唯一字符串索引列值不能包含 NUL 字符");
            int bytes = s.getBytes(StandardCharsets.UTF_8).length;
            int max = maxStringValueBytes(meta.unique());
            if (bytes > max)
                throw new MiniDbException(MiniDbException.Code.BTREE,
                        "索引键超长（上限 " + max + " 字节）: " + s);
            return;
        }
        if (!(v instanceof Number)) throw badKey(v);
    }

    /** 复合键中的 RID 打包：页号在前、槽号在后，有符号 long 序与 (pageId, slot) 序一致。 */
    static long packRid(Rid rid) {
        return ((long) rid.pageId() << 32) | (rid.slot() & 0xFFFFFFFFL);
    }

    private static byte[] valueBytes(IndexMeta meta, Object v) {
        if (meta.isString()) return BPlusTree.encodeString(v.toString());
        return BPlusTree.encodeLong(((Number) v).longValue());
    }

    /** 非唯一索引复合键：值编码在前、RID 在后。 */
    static byte[] composite(IndexMeta meta, Object v, long packedRid) {
        byte[] vb = valueBytes(meta, v);
        byte[] ridB = BPlusTree.encodeLong(packedRid);
        if (meta.isString()) {
            byte[] out = new byte[vb.length + 1 + ridB.length];
            System.arraycopy(vb, 0, out, 0, vb.length);
            out[vb.length] = 0; // 哨兵：UTF-8 值不含 0x00，短值前缀排在长值前
            System.arraycopy(ridB, 0, out, vb.length + 1, ridB.length);
            return out;
        }
        byte[] out = new byte[vb.length + ridB.length];
        System.arraycopy(vb, 0, out, 0, vb.length);
        System.arraycopy(ridB, 0, out, vb.length, ridB.length);
        return out;
    }

    private static byte[] minKey(IndexMeta meta, Object v) {
        return composite(meta, v, 0L);
    }

    private static byte[] maxKey(IndexMeta meta, Object v) {
        return composite(meta, v, Long.MAX_VALUE);
    }

    public static boolean insert(BPlusTree tree, IndexMeta meta, Object v, Rid rid) {
        if (v == null) return true; // NULL 不入索引
        validate(meta, v);
        if (meta.unique()) {
            if (meta.isString()) return tree.insert(v.toString(), rid);
            return tree.insert(((Number) v).longValue(), rid);
        }
        return tree.insertBytes(composite(meta, v, packRid(rid)), rid);
    }

    public static boolean delete(BPlusTree tree, IndexMeta meta, Object v, Rid rid) {
        if (v == null) return true;
        validate(meta, v);
        if (meta.unique()) {
            if (meta.isString()) return tree.delete(v.toString());
            return tree.delete(((Number) v).longValue());
        }
        return tree.deleteBytes(composite(meta, v, packRid(rid)));
    }

    /** 单个 RID 查找；非唯一索引返回该值的第一个匹配 RID（完整结果用 rangeScan）。 */
    public static Rid search(BPlusTree tree, IndexMeta meta, Object v) {
        if (v == null) return null;
        validate(meta, v);
        if (meta.unique()) {
            if (meta.isString()) return tree.search(v.toString());
            return tree.search(((Number) v).longValue());
        }
        List<Rid> hits = rangeScan(tree, meta, v, true, v, true);
        return hits.isEmpty() ? null : hits.get(0);
    }

    /** 键范围（字节边界）；from/to 为 null 表示无界。 */
    public record KeyRange(byte[] from, boolean fromInc, byte[] to, boolean toInc) {}

    /**
     * 把值域上下界换算成树键字节边界：
     *  - 唯一索引：值本身直接编码；
     *  - 非唯一索引：= v → [(v,minRid),(v,maxRid)]；>= v → (v,minRid)；
     *    > v → (v,maxRid) 含（哨兵无真实键）；<= v → (v,maxRid) 含；< v → (v,minRid) 不含。
     */
    public static KeyRange range(IndexMeta meta, Object from, boolean fromInc,
                                 Object to, boolean toInc) {
        if (meta.unique()) {
            byte[] lo = from == null ? null : valueBytes(meta, from);
            byte[] hi = to == null ? null : valueBytes(meta, to);
            return new KeyRange(lo, fromInc, hi, toInc);
        }
        byte[] lo = null, hi = null;
        boolean loInc = true, hiInc = true;
        if (from != null) {
            lo = fromInc ? minKey(meta, from) : maxKey(meta, from);
            loInc = true;
        }
        if (to != null) {
            if (toInc) {
                hi = maxKey(meta, to);
                hiInc = true;
            } else {
                hi = minKey(meta, to);
                hiInc = false;
            }
        }
        return new KeyRange(lo, loInc, hi, hiInc);
    }

    public static List<Rid> rangeScan(BPlusTree tree, IndexMeta meta,
                                      Object from, boolean fromInc, Object to, boolean toInc) {
        KeyRange kr = range(meta, from, fromInc, to, toInc);
        return tree.rangeScanBytes(kr.from(), kr.fromInc(), kr.to(), kr.toInc());
    }

    /** 索引列值比较（判断 UPDATE 是否需要维护索引）：LONG 数值比，STRING equals。 */
    public static boolean sameValue(String keyType, Object a, Object b) {
        if (IndexMeta.isStringKey(keyType)) return java.util.Objects.equals(a, b);
        if (a == null || b == null) return a == b;
        return ((Number) a).longValue() == ((Number) b).longValue();
    }
}
