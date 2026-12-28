package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 访问密码策略契约：前端（app.js/index.html）的长度校验与提示必须与后端
 * {@link com.ainvr.store.AccessKeyStore} 的 MIN_LEN/MAX_LEN 完全一致。
 * <p>背景（v2.3.3 修复）：用户报告「设置访问密码一个要 6 位一个要 10 位」——
 * 前端硬编码 6 位，后端 {@code AccessKeyStore.MIN_LEN=10}，导致首次设置/修改密码时
 * 先弹「至少 6 位」提示、提交后又被后端拒绝「至少 10 位」。修复后前端常量
 * {@code ACCESS_PW_MIN}/{@code ACCESS_PW_MAX} 与后端常量由本测试锁定，防止再次漂移。
 */
class PasswordPolicyContractTest {

    private static String resource(String name) throws Exception {
        try (InputStream in = PasswordPolicyContractTest.class.getResourceAsStream("/static/" + name)) {
            assertNotNull(in, "缺少静态资源 static/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void frontEndPasswordLimitsMatchBackEndConstants() throws Exception {
        int min = com.ainvr.store.AccessKeyStore.MIN_LEN;
        int max = com.ainvr.store.AccessKeyStore.MAX_LEN;

        String js = resource("app.js");
        String html = resource("index.html");

        // 前端常量必须逐字节对齐后端常量
        assertTrue(js.contains("var ACCESS_PW_MIN = " + min + ", ACCESS_PW_MAX = " + max + ";"),
                "app.js 的 ACCESS_PW_MIN/ACCESS_PW_MAX 必须与 AccessKeyStore.MIN_LEN/MAX_LEN 一致");

        // 两处入口（首次设置 + 修改密码）都必须引用常量而非硬编码数字
        assertTrue(js.contains("p1.length < ACCESS_PW_MIN"), "首次设置必须用 ACCESS_PW_MIN 校验");
        assertTrue(js.contains("p1.length > ACCESS_PW_MAX"), "首次设置必须用 ACCESS_PW_MAX 校验（与修改密码处对称）");
        assertTrue(js.contains("newPw.length < ACCESS_PW_MIN"), "修改密码必须用 ACCESS_PW_MIN 校验");
        assertTrue(js.contains("newPw.length > ACCESS_PW_MAX"), "修改密码必须用 ACCESS_PW_MAX 校验");

        // 提示文案随常量拼接，禁止再出现硬编码的旧位数
        assertFalse(js.contains("至少 6 位"), "app.js 不得残留「至少 6 位」硬编码提示");
        assertFalse(js.contains("至少 " + (min == 6 ? 10 : 6) + " 位"), "app.js 不得残留与后端矛盾的位数提示");
        assertTrue(html.contains("访问密码（至少 " + min + " 位）"),
                "设置页 label 必须与后端要求的最小位数一致");
        assertFalse(html.contains("至少 6 位"), "index.html 不得残留「至少 6 位」文案");
    }
}
