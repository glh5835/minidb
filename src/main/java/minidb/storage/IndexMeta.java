package minidb.storage;

/**
 * 索引元数据：名字、所在列、B+ 树根页号、键类型（LONG=整型 / STRING=VARCHAR）
 * 与唯一性。唯一索引沿用 value 单键编码；非唯一索引使用 (value, RID) 复合键。
 */
public record IndexMeta(String name, String column, int rootPage, String keyType, boolean unique) {
    public static final String KEY_LONG = "LONG";
    public static final String KEY_STRING = "STRING";

    public static boolean isStringKey(String keyType) {
        return KEY_STRING.equals(keyType);
    }

    public boolean isString() {
        return isStringKey(keyType);
    }
}
