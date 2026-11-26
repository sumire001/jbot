package com.bot.jone.mc;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * McInfoCollector 纯逻辑单测（不依赖 shell / 容器）。
 * 覆盖 JDK 需求映射、JDK 实际版本提取、以及分段原始输出的解析。
 */
class McInfoCollectorTest {

    // ---------------- requiredJdk ----------------

    @Test
    void requiredJdk_forOldVersions_isJava8() {
        assertEquals("Java 8", McInfoCollector.requiredJdk("1.12.2"));
        assertEquals("Java 8", McInfoCollector.requiredJdk("1.16.5"));
    }

    @Test
    void requiredJdk_for17Range_isJava17() {
        assertEquals("Java 17", McInfoCollector.requiredJdk("1.17.1"));
        assertEquals("Java 17", McInfoCollector.requiredJdk("1.19.4"));
        assertEquals("Java 17", McInfoCollector.requiredJdk("1.20.1"));
        assertEquals("Java 17", McInfoCollector.requiredJdk("1.20.4"));
    }

    @Test
    void requiredJdk_for205And21Plus_isJava21() {
        assertEquals("Java 21", McInfoCollector.requiredJdk("1.20.5"));
        assertEquals("Java 21", McInfoCollector.requiredJdk("1.20.6"));
        assertEquals("Java 21", McInfoCollector.requiredJdk("1.21.1"));
    }

    @Test
    void requiredJdk_invalid_returnsDash() {
        assertEquals("-", McInfoCollector.requiredJdk(null));
        assertEquals("-", McInfoCollector.requiredJdk(""));
        assertEquals("-", McInfoCollector.requiredJdk("abc"));
        assertEquals("-", McInfoCollector.requiredJdk("1.20"));
    }

    // ---------------- jdkMajor ----------------

    @Test
    void jdkMajor_extractsModern() {
        assertEquals("Java 17", McInfoCollector.jdkMajor("openjdk version \"17.0.12\" 2024-07-16 LTS"));
        assertEquals("Java 21", McInfoCollector.jdkMajor("openjdk version \"21.0.3\" 2024-04-16"));
    }

    @Test
    void jdkMajor_extractsJava8Style() {
        assertEquals("Java 8", McInfoCollector.jdkMajor("java version \"1.8.0_412\""));
    }

    @Test
    void jdkMajor_missing_returnsDash() {
        assertEquals("-", McInfoCollector.jdkMajor(null));
        assertEquals("-", McInfoCollector.jdkMajor(""));
    }

    // ---------------- parse ----------------

    private static final String SAMPLE = String.join("\n",
            "===VERSION===",
            "forge-1.20.1-47.2.0",
            "===LOADER===",
            "FORGE",
            "===MCVER===",
            "1.20.1",
            "===MODS===",
            "12",
            "jei-1.20.1-forge-15.2.0.27",
            "create-0.5.1-f",
            "tinyredstone-1.2.3",
            "===JDK===",
            "openjdk version \"17.0.12\" 2024-07-16 LTS",
            "===UPTIME===",
            "1-03:22:10",
            "===DISK===",
            "12G / 30G",
            "===WORLD===",
            "8.5G",
            "===BACKUP===",
            "world_20261101_120000.tar.gz",
            "===BACKUPCOUNT===",
            "5"
    );

    @Test
    void parse_forgeSample_fillsAllFields() {
        McInfoCollector collector = new McInfoCollector(null, null);
        McInfo info = collector.parse(SAMPLE);

        assertNotNull(info);
        assertEquals("Forge", info.getLoaderType());
        assertEquals("47.2.0", info.getLoaderVersion());
        assertEquals("1.20.1", info.getMcVersion());
        assertEquals(12, info.getModCount());
        assertEquals(3, info.getModSample().size());
        assertEquals("Java 17", info.getJdkActual());
        assertEquals("Java 17", info.getJdkRequired());
        assertEquals("1-03:22:10", info.getUptime());
        assertEquals("12G / 30G", info.getDisk());
        assertEquals("8.5G", info.getWorldSize());
        assertEquals("world_20261101_120000.tar.gz", info.getLastBackup());
        assertEquals(5, info.getBackupCount());
    }

    @Test
    void parse_neoforgeWithoutMcInVersion_fallsBackToMcver() {
        String raw = String.join("\n",
                "===VERSION===",
                "neoforge-20.4.80-beta",
                "===LOADER===",
                "NEOFORGE",
                "===MCVER===",
                "1.21.1",
                "===MODS===",
                "0",
                "===JDK===",
                "openjdk version \"21.0.3\"",
                "===UPTIME===",
                "-",
                "===DISK===",
                "12G / 30G",
                "===WORLD===",
                "-",
                "===BACKUP===",
                "-",
                "===BACKUPCOUNT===",
                "0"
        );
        McInfo info = new McInfoCollector(null, null).parse(raw);
        assertEquals("NeoForge", info.getLoaderType());
        assertEquals("20.4.80-beta", info.getLoaderVersion());
        assertEquals("1.21.1", info.getMcVersion());
        assertEquals("Java 21", info.getJdkActual());
        assertEquals("Java 21", info.getJdkRequired());
        assertEquals("-", info.getUptime());
    }

    @Test
    void parse_nullOrBlank_returnsNull() {
        McInfoCollector collector = new McInfoCollector(null, null);
        assertNull(collector.parse(null));
        assertNull(collector.parse("   "));
    }
}
