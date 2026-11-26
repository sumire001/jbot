package com.bot.jone.mc;

/**
 * /mc info 回包格式化。
 *  - publicBlock：所有人可见（版本 / 在线 / 地址），不含内网 RCON、进程、磁盘、mod 清单等运维信息。
 *  - adminBlock：仅管理员，含 JDK 匹配预警、mods 清单、运行时长、磁盘、存档、备份。
 * 二者都用 McText.clip 收敛长度，最终由 McService 的 Reply 再统一截断到 maxMessageLength。
 */
public final class McInfoFormatter {

    private McInfoFormatter() {
    }

    public static String publicBlock(McInfo info, String onlineLine, boolean running, String address) {
        StringBuilder sb = new StringBuilder();
        sb.append("状态：").append(running ? "运行中" : "未运行").append('\n');
        sb.append("版本：MC ").append(info.getMcVersion()).append('\n');
        sb.append("加载器：").append(info.getLoaderType()).append(' ')
                .append(info.getLoaderVersion()).append('\n');
        sb.append(onlineLine).append('\n');
        sb.append("地址：").append(address).append('\n');
        return sb.toString();
    }

    public static String adminBlock(McInfo info) {
        StringBuilder sb = new StringBuilder();
        sb.append("JDK：").append(info.getJdkActual()).append('\n');
        sb.append("mods：").append(info.getModCount()).append(" 个");
        if (!info.getModSample().isEmpty()) {
            sb.append("（样例：").append(String.join("、", info.getModSample()));
            int more = info.getModCount() - info.getModSample().size();
            if (more > 0) {
                sb.append(" 等 ").append(more).append(" 个");
            }
            sb.append("）");
        }
        sb.append('\n');
        sb.append("运行时长：").append(info.getUptime()).append('\n');
        sb.append("磁盘剩余：").append(info.getDisk()).append('\n');
        sb.append("存档大小：").append(info.getWorldSize()).append('\n');
        sb.append("最近备份：").append(info.getLastBackup())
                .append("（共 ").append(info.getBackupCount()).append(" 份）\n");
        return sb.toString();
    }
}
