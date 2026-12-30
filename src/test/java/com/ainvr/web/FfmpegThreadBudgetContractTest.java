package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.3.3 内存治理契约：所有 FFmpeg 编解码上下文（avcodec_open2 的目标）必须显式
 * {@code thread_count(1)}，防止 libavcodec/libx264 按核数默认开线程，在多路摄像头
 * 常驻 + 周期性截帧场景下线程池与 native 栈内存无界累积（对应 12-25 真机 ~600MB 堆外内存问题）。
 */
class FfmpegThreadBudgetContractTest {

    private static final Path MAIN_JAVA = Path.of("src/main/java");

    @Test
    void everyCodecOpenSiteSetsSingleThread() throws IOException {
        assertTrue(Files.isDirectory(MAIN_JAVA), "源码目录存在：" + MAIN_JAVA.toAbsolutePath());
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(MAIN_JAVA)) {
            sources = walk.filter(p -> p.toString().endsWith(".java")).toList();
        }
        assertTrue(sources.size() > 20, "主源码文件数量合理");

        Pattern openCall = Pattern.compile("\\bavcodec_open2\\s*\\(");
        int totalOpens = 0;
        List<String> violations = new java.util.ArrayList<>();
        for (Path p : sources) {
            String src = Files.readString(p);
            // 跳过 import 行
            String body = src.replaceAll("(?m)^\\s*import .*;\\s*$", "");
            Matcher m = openCall.matcher(body);
            int opens = 0;
            while (m.find()) {
                opens++;
            }
            if (opens == 0) {
                continue;
            }
            totalOpens += opens;
            int limits = countOccurrences(body, "thread_count(1)");
            if (limits < opens) {
                violations.add(p.getFileName() + "：avcodec_open2=" + opens + " 处，thread_count(1)=" + limits + " 处");
            }
        }
        assertTrue(totalOpens >= 9, "编解码打开点数量符合预期，实际=" + totalOpens);
        assertEquals(List.of(), violations,
                "以下文件的编解码上下文未全部设置 thread_count(1)（v2.3.3 内存治理契约）：" + violations);
    }

    private static int countOccurrences(String s, String needle) {
        int n = 0, idx = 0;
        while ((idx = s.indexOf(needle, idx)) >= 0) {
            n++;
            idx += needle.length();
        }
        return n;
    }
}
