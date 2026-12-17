package com.ainvr.web;

import com.ainvr.hub.StreamHub;
import com.ainvr.rtsp.RtspServer;
import com.ainvr.web.config.NvrProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 监听地址安全契约（飞牛审核 2026-12-17 反馈：应用对 IPv6 全地址监听端口，公网 IPv6 设备有暴露风险）。
 *
 * <p>锁定「默认仅本机回环 + 向导可选开放」：Web(Tomcat) 与 RTSP 两个 TCP 监听源默认都必须是
 * 127.0.0.1，且打包模板必须在安装时写入回环地址，只有向导显式开启才改为 0.0.0.0。</p>
 */
class ListenAddressSafetyTest {

    private static final Path ROOT = Path.of(System.getProperty("user.dir"));

    private static String read(String rel) throws Exception {
        return Files.readString(ROOT.resolve(rel), StandardCharsets.UTF_8);
    }

    @Test
    void applicationYmlBindsLoopbackByDefault() throws Exception {
        String yml = read("src/main/resources/application.yml");
        assertTrue(yml.contains("address: 127.0.0.1"),
                "server.address 必须默认回环，否则 Spring Boot/Tomcat 会绑 IPv6 全地址 ::");
        assertTrue(yml.contains("rtsp-bind-address: 127.0.0.1"),
                "RTSP 监听地址必须默认回环，否则 Netty bind(port) 会监听全地址");
        assertFalse(yml.matches("(?s).*address:\\s*(0\\.0\\.0\\.0|::).*"),
                "application.yml 不得默认写全地址监听");
    }

    @Test
    void nvrPropertiesDefaultRtspBindIsLoopback() {
        NvrProperties props = new NvrProperties();
        assertEquals("127.0.0.1", props.getRtspBindAddress(),
                "NvrProperties.rtspBindAddress 默认必须是回环");
        props.setRtspBindAddress("  ");
        assertEquals("127.0.0.1", props.getRtspBindAddress(),
                "空白地址应归一为回环");
        props.setRtspBindAddress("0.0.0.0");
        assertEquals("0.0.0.0", props.getRtspBindAddress(),
                "显式开启局域网直连时应保留 0.0.0.0");
    }

    @Test
    void rtspServerUsesConfiguredBindAddress() {
        // 仅验证监听地址字段，不启动服务，connector 传 null 即可
        RtspServer server = new RtspServer(8554, new StreamHub(), null, null, "127.0.0.1");
        assertEquals("127.0.0.1", server.getBindAddress(),
                "Web 打包场景的 RTSP 应绑定回环");
        // 旧构造保持 CLI 全地址行为，不影响本地调试
        RtspServer legacy = new RtspServer(8554, new StreamHub(), null);
        assertEquals("0.0.0.0", legacy.getBindAddress(),
                "CLI 旧构造应保持原全地址行为");
        // 空白地址归一为回环
        RtspServer blank = new RtspServer(8554, new StreamHub(), null, null, "  ");
        assertEquals("127.0.0.1", blank.getBindAddress(),
                "空白监听地址应归一为回环");
    }

    @Test
    void packagingTemplateWritesLoopbackAndOptInSwitch() throws Exception {
        String callback = read("飞牛打包/template/cmd/install_callback");
        assertTrue(callback.contains("BIND_ADDR=\"127.0.0.1\""),
                "install_callback 默认监听地址必须是回环");
        assertTrue(callback.contains("wizard_lan_listen"),
                "install_callback 必须读取向导的局域网直连开关");
        assertTrue(callback.contains("BIND_ADDR=\"0.0.0.0\""),
                "仅显式开启时才写全地址");
        assertTrue(callback.contains("address: ${BIND_ADDR}"),
                "必须把 address 写入 fnOS 配置覆盖默认的 server.address");
        assertTrue(callback.contains("rtsp-bind-address: ${BIND_ADDR}"),
                "必须把 rtsp-bind-address 写入 fnOS 配置");

        String wizard = read("飞牛打包/template/wizard/install");
        assertTrue(wizard.contains("\"field\": \"wizard_lan_listen\""),
                "向导必须提供局域网直连开关");
        assertTrue(wizard.contains("\"type\": \"switch\""),
                "局域网直连开关应为 switch 类型");
    }

    @Test
    void rtspBindCallUsesBindAddressNotBarePort() throws Exception {
        String src = read("src/main/java/com/ainvr/rtsp/RtspServer.java");
        assertTrue(src.contains("b.bind(bindAddress, listenPort)"),
                "Netty bind 必须带 bindAddress，不得再裸 bind(port) 监听全地址");
        assertFalse(src.contains("b.bind(listenPort)"),
                "不得残留裸 bind(port)");
    }
}
