package com.bot.jone.handler;

import java.util.ArrayList;
import java.util.List;

/**
 * 长文本按句子切分为多段，用于把 AI 的一次性长回复分成多条 QQ 消息发送。
 *
 * 切分规则：
 *  - 优先在中文/英文句末标点（。？！?!；;）和换行处断开，标点保留在句尾，不吞掉；
 *  - 右引号/右括号等闭合符号跟随前一句，避免出现「……。」「……」被拆开；
 *  - 连续短句会合并到同一段，直到加入下一句会超过 maxLen 为止，避免一条一句刷屏；
 *  - 单句本身超过 maxLen 时按字数硬切（兜底，正常聊天句子不会这么长）。
 */
public final class MessageSplitter {

    private MessageSplitter() {}

    /**
     * @param text   原始文本
     * @param maxLen 每段最大字符数（必须 > 0）
     * @return 切分后的段落列表，输入为空时返回空列表
     */
    public static List<String> split(String text, int maxLen) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isEmpty() || maxLen <= 0) {
            return result;
        }
        String src = text.trim();
        if (src.isEmpty()) {
            return result;
        }

        StringBuilder cur = new StringBuilder();
        for (String sentence : splitIntoSentences(src)) {
            if (sentence.isEmpty()) {
                continue;
            }
            // 单句超过上限：先把已有内容吐出，再对这句按字数硬切
            String rest = sentence;
            while (rest.length() > maxLen) {
                if (cur.length() > 0) {
                    result.add(cur.toString().trim());
                    cur.setLength(0);
                }
                // 标点不落单：切点后若紧跟标点/闭合符号，一并纳入当前段，
                // 避免「第一句话」/「。」或段落以孤立右引号开头
                int cut = maxLen;
                while (cut < rest.length() && (isBreak(rest.charAt(cut)) || isClosing(rest.charAt(cut)))) {
                    cut++;
                }
                result.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            if (rest.isEmpty()) {
                continue;
            }
            // 加入这句会超限：先吐出当前段
            if (cur.length() > 0 && cur.length() + rest.length() > maxLen) {
                result.add(cur.toString().trim());
                cur.setLength(0);
            }
            cur.append(rest);
        }
        if (cur.length() > 0) {
            result.add(cur.toString().trim());
        }
        return result;
    }

    /** 在句末标点/换行处断句，标点与闭合符号保留在前一句。 */
    private static List<String> splitIntoSentences(String text) {
        List<String> sentences = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!isBreak(c)) {
                continue;
            }
            int end = i + 1;
            // 闭合符号跟着前一句走：」。 「！」 ...） 等
            while (end < text.length() && isClosing(text.charAt(end))) {
                end++;
            }
            sentences.add(text.substring(start, end));
            start = end;
            i = end - 1;
        }
        if (start < text.length()) {
            sentences.add(text.substring(start));
        }
        return sentences;
    }

    /**
     * 按 AI 输出的分隔符把回复拆成多条真人式消息。空段丢弃；无分隔符时返回单元素列表（原文本）。
     * @param text   原始回复
     * @param marker 分隔符（会被正则转义后精确匹配）
     */
    public static List<String> splitByMarker(String text, String marker) {
        List<String> result = new ArrayList<>();
        if (text == null || marker == null || marker.isEmpty()) {
            if (text != null && !text.trim().isEmpty()) {
                result.add(text.trim());
            }
            return result;
        }
        for (String part : text.split(java.util.regex.Pattern.quote(marker), -1)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        if (result.isEmpty()) {
            result.add(text.trim());
        }
        return result;
    }

    /**
     * 按 AI 回复里的换行拆成多条真人式消息。
     * 模型常常不会输出特殊标记，而是直接用换行分句——这才是最自然的真人聊天节奏，
     * 因此把每个非空行当作一条消息发送。单行过长时再用机械切分细化，避免一条刷屏。
     *
     * @param text   原始回复
     * @param maxLen 单行最大长度，<=0 表示不细拆
     * @return 拆好的消息列表；无换行或只有一行时返回单元素列表
     */
    public static List<String> splitByNewline(String text, int maxLen) {
        List<String> result = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) {
            return result;
        }
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (maxLen > 0 && trimmed.length() > maxLen) {
                result.addAll(split(trimmed, maxLen));
            } else {
                result.add(trimmed);
            }
        }
        if (result.isEmpty()) {
            result.add(text.trim());
        }
        return result;
    }

    /** 清掉正文里残留的分隔符。 */
    public static String stripMarker(String text, String marker) {
        if (text == null || marker == null || marker.isEmpty()) {
            return text;
        }
        return text.replace(marker, "");
    }

    private static boolean isBreak(char c) {
        return c == '。' || c == '？' || c == '！' || c == ';' || c == '；'
                || c == '?' || c == '!' || c == '\n' || c == '\r';
    }

    private static boolean isClosing(char c) {
        return c == '”' || c == '’' || c == '）' || c == ')' || c == '】'
                || c == ']' || c == '』' || c == '」' || c == '》' || c == '〉'
                || c == '＞' || c == '>' || c == '"';
    }
}
