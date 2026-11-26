package com.bot.jone.mc;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class McModsServiceTest {

    @Test
    void parse_skipsBadLinesAndSorts() {
        String raw = "z.jar\t123\nbad name.jar\t50\n../evil.jar\t99\na.jar\t45\nb.txt\t10\n";
        List<McModsService.ModFile> list = McModsService.parse(raw);
        assertEquals(2, list.size());
        assertEquals("a.jar", list.get(0).getName());
        assertEquals(45, list.get(0).getSize());
        assertEquals("z.jar", list.get(1).getName());
        assertEquals(123, list.get(1).getSize());
    }

    @Test
    void parse_allowsPlusInForgeModName() {
        String raw = "ysm-2.6.5-forge+mc1.20.1-release.jar\t63269843\n";
        List<McModsService.ModFile> list = McModsService.parse(raw);
        assertEquals(1, list.size());
        assertEquals("ysm-2.6.5-forge+mc1.20.1-release.jar", list.get(0).getName());
        assertEquals(63269843L, list.get(0).getSize());
        assertTrue(McShellExecutor.isSafeModName("ysm-2.6.5-forge+mc1.20.1-release.jar"));
        // 路径穿越仍应拒绝
        assertFalse(McShellExecutor.isSafeModName("../evil.jar"));
        assertFalse(McShellExecutor.isSafeModName("evil+../x.jar"));
    }

    @Test
    void isSyncToolJar_filtered() {
        assertTrue(McShellExecutor.isSyncToolJar("mc-mods-sync.jar", "mc-mods-sync.jar"));
        assertTrue(McShellExecutor.isSyncToolJar("MC-MODS-SYNC.JAR", "mc-mods-sync.jar"));
        assertTrue(McShellExecutor.isSyncToolJar("custom-sync.jar", "custom-sync.jar"));
        assertFalse(McShellExecutor.isSyncToolJar("ysm-2.6.5-forge+mc1.20.1-release.jar", "mc-mods-sync.jar"));
        assertFalse(McShellExecutor.isSyncToolJar(null, "mc-mods-sync.jar"));
    }

    @Test
    void parseArgs_variants() {
        McModsService.ParsedArgs a = McModsService.parseArgs("-n 3 -d");
        assertEquals(3, a.getPageNo());
        assertTrue(a.isDownload());

        a = McModsService.parseArgs("-n2");
        assertEquals(2, a.getPageNo());
        assertFalse(a.isDownload());

        a = McModsService.parseArgs("5");
        assertEquals(5, a.getPageNo());

        a = McModsService.parseArgs("-d");
        assertEquals(1, a.getPageNo());
        assertTrue(a.isDownload());

        a = McModsService.parseArgs("");
        assertEquals(1, a.getPageNo());
        assertFalse(a.isDownload());
    }

    @Test
    void renderPage_pagination() {
        McConfig cfg = new McConfig();
        cfg.setModsPageSize(2);
        McModsService svc = new McModsService(null, cfg);
        List<McModsService.ModFile> all = Arrays.asList(
                new McModsService.ModFile("a.jar", 1),
                new McModsService.ModFile("b.jar", 2),
                new McModsService.ModFile("c.jar", 3),
                new McModsService.ModFile("d.jar", 4),
                new McModsService.ModFile("e.jar", 5));

        String p1 = svc.renderPage(all, 1);
        assertTrue(p1.contains("1.a"));
        assertTrue(p1.contains("2.b"));
        assertTrue(p1.contains("共5个 第1页 1/3页"));
        assertFalse(p1.contains("3.c"));

        String p3 = svc.renderPage(all, 3);
        assertTrue(p3.contains("5.e"));
        assertTrue(p3.contains("共5个 第3页 3/3页"));

        String p99 = svc.renderPage(all, 99);
        assertTrue(p99.contains("第3页 3/3页"));

        String empty = svc.renderPage(java.util.Collections.emptyList(), 1);
        assertTrue(empty.contains("共0个 第1页 1/1页"));
    }
}
