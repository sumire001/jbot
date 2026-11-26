package com.bot.jone.mc;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * /mc info 采集到的服务器静态信息快照。
 * 全部来自文件 / shell，不依赖 RCON，因此服务未运行时也能填充（UPTIME 例外）。
 */
@Data
public class McInfo {

    /** 加载器类型：Forge / NeoForge / Fabric / Unknown */
    private String loaderType = "Unknown";
    /** 加载器版本，如 47.2.0（Forge 构建号）；Fabric 为 loader 版本 */
    private String loaderVersion = "-";
    /** Minecraft 版本，如 1.20.1 */
    private String mcVersion = "-";
    /** mods 数量 */
    private int modCount;
    /** 摘要中展示的 mods 样例（最多 infoModsSample 条） */
    private List<String> modSample = new ArrayList<>();
    /** 实际 JDK 版本（java -version 首行提取的 major，如 17），读不到为 "-" */
    private String jdkActual = "-";
    /** 该 MC 版本要求的 JDK，由 requiredJdk(mcVersion) 推导 */
    private String jdkRequired = "-";
    /** 运行时长（ps etime），未运行为 "-" */
    private String uptime = "-";
    /** 磁盘可用/总量，如 "12G / 30G" */
    private String disk = "-";
    /** 世界存档大小，如 8.5G */
    private String worldSize = "-";
    /** 最近一次备份文件名，无备份为 "-" */
    private String lastBackup = "-";
    /** 备份份数 */
    private int backupCount;
    /** 采集时间戳（ms） */
    private long collectedAt = System.currentTimeMillis();
}
