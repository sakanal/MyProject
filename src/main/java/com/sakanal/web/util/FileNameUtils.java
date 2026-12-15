package com.sakanal.web.util;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * 文件名/目录名清洗工具
 * 统一定义画师名、标题、Yande 标签目录的安全名称规则：
 * 1. 非法路径字符与空格替换为安全字符
 * 2. 移除控制字符、零宽字符、BOM、私用区等不可见字符
 * 3. 规避 Windows 保留名、结尾点号与超长名称
 *
 * @author sakanal
 */
public final class FileNameUtils {

    /**
     * 单个文件名分片的最大长度（按码点计），给扩展名和目录层级预留空间
     */
    private static final int MAX_NAME_LENGTH = 80;

    /**
     * Windows 保留设备名（不含扩展名时同样保留）
     */
    private static final Pattern WINDOWS_RESERVED_NAME = Pattern.compile("^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$");

    private FileNameUtils() {
    }

    /**
     * 清洗名称，可安全用于文件名和目录名
     *
     * @param name 原始名称
     * @return 清洗后的名称，原始名称为 null 时返回 null
     */
    public static String sanitize(String name) {
        if (name == null) {
            return null;
        }
        // 统一 Unicode 组合形式，避免不同编码展现为相同名称却落成不同文件
        String normalized = Normalizer.normalize(name, Normalizer.Form.NFC);
        StringBuilder builder = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); ) {
            int codePoint = normalized.codePointAt(i);
            i += Character.charCount(codePoint);
            if (codePoint == '/' || codePoint == '\\' || codePoint == ':' || codePoint == '*'
                    || codePoint == '?' || codePoint == '"' || codePoint == '<' || codePoint == '>'
                    || codePoint == '|') {
                builder.append('·');
            } else if (Character.isWhitespace(codePoint)) {
                builder.append('_');
            } else if (isInvisibleOrInvalid(codePoint)) {
                builder.append('_');
            } else {
                builder.appendCodePoint(codePoint);
            }
        }

        String result = builder.toString();
        // Windows 不允许文件名以点号或空格结尾
        while (result.endsWith(".")) {
            result = result.substring(0, result.length() - 1) + "_";
        }
        if (result.isEmpty()) {
            return "_";
        }

        // 保留名按“第一个点号之前的部分”判断，如 CON、NUL.txt 都不可用
        int dotIndex = result.indexOf('.');
        String baseName = dotIndex >= 0 ? result.substring(0, dotIndex) : result;
        if (WINDOWS_RESERVED_NAME.matcher(baseName.toUpperCase()).matches()) {
            result = "_" + result;
        }

        if (result.codePointCount(0, result.length()) > MAX_NAME_LENGTH) {
            int endIndex = result.offsetByCodePoints(0, MAX_NAME_LENGTH);
            result = result.substring(0, endIndex);
        }
        return result;
    }

    /**
     * 是否为控制字符、格式字符（零宽/BOM）、私用区等不可见或不可移植字符
     */
    private static boolean isInvisibleOrInvalid(int codePoint) {
        int type = Character.getType(codePoint);
        return Character.isISOControl(codePoint)
                || type == Character.FORMAT
                || type == Character.PRIVATE_USE
                || type == Character.SURROGATE
                || type == Character.UNASSIGNED
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR;
    }
}
