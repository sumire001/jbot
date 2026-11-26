package com.bot.jone.handler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MessageSplitter 纯逻辑单测：按句子切分、标点保留、短句合并、超长硬切。
 */
class MessageSplitterTest {

    @Test
    void shortText_staysAsOnePart() {
        List<String> parts = MessageSplitter.split("你好呀，今天怎么样？", 200);
        assertEquals(1, parts.size());
        assertEquals("你好呀，今天怎么样？", parts.get(0));
    }

    @Test
    void splitsOnChinesePunctuation_andKeepsPunctuation() {
        String text = "第一句话。第二句话！第三句话？";
        List<String> parts = MessageSplitter.split(text, 4);
        // 每句都超过4字上限，逐句硬切/单句成段，标点归属正确
        assertTrue(parts.size() >= 3, "应至少切成3段，实际=" + parts);
        assertEquals("第一句话。", parts.get(0));
        assertTrue(parts.get(parts.size() - 1).endsWith("？"));
    }

    @Test
    void mergesShortSentences_untilLimitReached() {
        String text = "甲。乙。丙。丁。";
        List<String> parts = MessageSplitter.split(text, 4);
        // 每句2字，两段合成一段（甲乙 / 丙丁）
        assertEquals(2, parts.size(), "实际=" + parts);
        assertEquals("甲。乙。", parts.get(0));
        assertEquals("丙。丁。", parts.get(1));
    }

    @Test
    void longSingleSentence_isHardCutByLength() {
        String text = "一二三四五六七八九十"; // 无标点单句10字
        List<String> parts = MessageSplitter.split(text, 4);
        assertEquals(3, parts.size(), "实际=" + parts);
        assertEquals("一二三四", parts.get(0));
        assertEquals("五六七八", parts.get(1));
        assertEquals("九十", parts.get(2));
    }

    @Test
    void closingQuote_staysWithPreviousSentence() {
        String text = "他说「你好。」然后走了。";
        List<String> parts = MessageSplitter.split(text, 6);
        // 「你好。」后的右引号应跟前一句，不单独成段
        for (String p : parts) {
            assertFalse(p.startsWith("」"), "右引号不应单独成段: " + parts);
        }
    }

    @Test
    void splitByNewline_personaLines_becomesSeparateMessages() {
        String reply = "嗯 版本对上了就行 1.20.1 forge\n"
                + "装那个ysm模组 版本得跟服务器一样 2.6.5\n"
                + "地址复制进去直接连 服务器现在空着呢\n"
                + "哎对了 Java 25 有点新 你本地最好也整新点的";
        java.util.List<String> parts = MessageSplitter.splitByNewline(reply, 200);
        assertEquals(4, parts.size());
        assertTrue(parts.get(0).contains("1.20.1 forge"));
        assertTrue(parts.get(1).contains("ysm模组"));
        assertTrue(parts.get(2).contains("直接连"));
        assertTrue(parts.get(3).contains("Java 25"));
        // 每条都不带换行残留
        for (String p : parts) assertFalse(p.contains("\n"));
    }

    @Test
    void splitByNewline_skipsBlankAndOversize() {
        java.util.List<String> parts = MessageSplitter.splitByNewline("第一行\n\n第二行\n   \n第三行", 200);
        assertEquals(3, parts.size());
        // 单行超过 maxLen 时退化为机械切分
        java.util.List<String> longLine = MessageSplitter.splitByNewline("一二三四五六七八九十", 4);
        assertTrue(longLine.size() > 1);
    }

    @Test
    void emptyInput_returnsEmptyList() {
        assertTrue(MessageSplitter.split(null, 200).isEmpty());
        assertTrue(MessageSplitter.split("   ", 200).isEmpty());
        assertTrue(MessageSplitter.split("abc", 0).isEmpty());
    }

    // ---------------- 真人式分段（按标记）----------------

    @Test
    void splitByMarker_splitsIntoPersonaMessages() {
        String marker = "⟦BRK⟧";
        List<String> parts = MessageSplitter.splitByMarker("你好呀" + marker + "刚才在忙没看到" + marker + "现在说吧", marker);
        assertEquals(3, parts.size(), "实际=" + parts);
        assertEquals("你好呀", parts.get(0));
        assertEquals("刚才在忙没看到", parts.get(1));
        assertEquals("现在说吧", parts.get(2));
    }

    @Test
    void splitByMarker_noMarker_returnsSinglePart() {
        List<String> parts = MessageSplitter.splitByMarker("就一句话", "⟦BRK⟧");
        assertEquals(1, parts.size());
        assertEquals("就一句话", parts.get(0));
    }

    @Test
    void splitByMarker_dropsEmptySegments() {
        List<String> parts = MessageSplitter.splitByMarker("甲⟦BRK⟧  ⟦BRK⟧乙", "⟦BRK⟧");
        assertEquals(2, parts.size(), "实际=" + parts);
        assertEquals("甲", parts.get(0));
        assertEquals("乙", parts.get(1));
    }

    @Test
    void stripMarker_removesResidualMarker() {
        assertEquals("你好刚才在忙", MessageSplitter.stripMarker("你好⟦BRK⟧刚才在忙", "⟦BRK⟧"));
        assertEquals("原文本", MessageSplitter.stripMarker("原文本", "⟦BRK⟧"));
    }
}
