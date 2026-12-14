package com.llf.ai.domain.db.model.valobj;

/**
 * MySQL 库名、表名、列名标识符校验与反引号转义工具。
 * 支持连字符、数字开头及常见 Unicode 标识符（最长 64 字符），拒绝控制字符与空白注入。
 */
public final class MysqlIdentifiers {

    public static final int MAX_LENGTH = 64;

    private MysqlIdentifiers() {
    }

    public static boolean isValid(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '-')) {
                return false;
            }
        }
        return true;
    }

    public static String requireValid(String value, String fieldName) {
        if (!isValid(value)) {
            throw new IllegalArgumentException((fieldName == null ? "数据库对象" : fieldName) + "标识符不合法");
        }
        return value;
    }

    public static String quote(String identifier, String fieldName) {
        String valid = requireValid(identifier, fieldName);
        return "`" + valid.replace("`", "``") + "`";
    }

    public static String quote(String identifier) {
        return quote(identifier, "数据库对象");
    }
}
