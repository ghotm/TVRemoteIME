package com.android.tvremoteime.browser;

import org.json.JSONObject;

/**
 * QuickJS 宿主访问当前 BrowserActivity Page Agent 的桥（进程内单例，由当前前台 BrowserActivity 设置）。
 * 所有方法由非 UI 线程调用；实现负责切换到 UI 线程执行并等待。
 */
public interface PageAgentBridge {
    /** 当前页面环境快照（pageUrl/prevUrl/host/channel/channelKey），无页面时返回空对象。 */
    JSONObject pageEnv();

    /** 调用 Page Agent op（dom.* / video.* / navigate / episodes.set / qualities.set）。失败抛异常。 */
    JSONObject callPage(String op, JSONObject args) throws Exception;

    /** 当前页面是否就绪。 */
    boolean isPageReady();

    /** 当前插件 ID。 */
    String currentPluginId();

    /** 当前页面同站记录器中的请求头值；无记录返回 null（不暴露给插件 JS，只由宿主请求附加）。 */
    default String pageHeader(String url, String name) { return null; }

    /** 设置插件返回的主 video 选择器或 DOM 句柄（JSON 字面量：字符串或 {"__handle":"..."}）。 */
    default void setVideoOverride(String rawJson) { }

    /** 在页面上注入一次真实触摸点击（页面收到 isTrusted 事件）。坐标为 WebView 内 CSS 像素。 */
    default boolean tapAt(float x, float y) { return false; }
}
