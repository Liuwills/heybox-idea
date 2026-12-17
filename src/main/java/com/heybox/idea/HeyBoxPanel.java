package com.heybox.idea;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.heybox.idea.core.HeyBoxApiException;
import com.heybox.idea.core.HeyBoxService;
import com.heybox.idea.settings.HeyBoxSettings;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.ui.JBColor;
import com.intellij.ui.content.Content;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.ui.jcef.JBCefJSQuery;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.handler.CefLoadHandlerAdapter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HeyBox 工具窗口内容：基于 JCEF 的内嵌页面 + Java 桥。
 *
 * <p>页面（web/index.html + app.css + app.js）负责全部渲染；Java 侧暴露
 * {@code window.__heyboxSend(json)} 接收 RPC 请求，并通过
 * {@code window.__heyboxReceive(json)} 回传响应与事件。
 */
public final class HeyBoxPanel implements Disposable {

    private static final Logger LOG = Logger.getInstance(HeyBoxPanel.class);
    private static final Gson GSON = new Gson();

    private final Project project;
    private final ToolWindow toolWindow;
    private final Content content;
    private final HeyBoxService service;
    private final HeyBoxSettings settings;
    private final JBCefBrowser browser;
    private final JBCefJSQuery jsQuery;
    private final AtomicBoolean disposed = new AtomicBoolean(false);
    private final Deque<JsonObject> pendingEvents = new ArrayDeque<>();
    private final Runnable settingsListener = this::onSettingsChanged;
    private volatile boolean pageReady = false;

    public HeyBoxPanel(@NotNull Project project, @NotNull ToolWindow toolWindow, @NotNull Content content,
                       @NotNull HeyBoxService service) {
        this.project = project;
        this.toolWindow = toolWindow;
        this.content = content;
        this.service = service;
        this.settings = service.getSettings();
        this.browser = new JBCefBrowser();
        this.jsQuery = JBCefJSQuery.create((JBCefBrowserBase) this.browser);
        this.jsQuery.addHandler(this::onBridgeMessage);
        this.browser.getJBCefClient().addLoadHandler(new CefLoadHandlerAdapter() {
            @Override
            public void onLoadEnd(CefBrowser cefBrowser, CefFrame frame, int httpStatusCode) {
                if (frame == null || !frame.isMain()) return;
                ApplicationManager.getApplication().invokeLater(HeyBoxPanel.this::injectBridge, ModalityState.any());
            }
        }, this.browser.getCefBrowser());
        this.browser.loadHTML(HtmlAssets.buildIndexHtml(JBColor.isBright() ? "light" : "dark"), HtmlAssets.BASE_URL);
        service.registerPanel(this);
        settings.addListener(settingsListener);
        updateWindowName();
    }

    public @NotNull Project getProject() {
        return project;
    }

    public @NotNull JComponent getComponent() {
        return browser.getComponent();
    }

    // ─── 桥接：JS → Java ───

    private @Nullable JBCefJSQuery.Response onBridgeMessage(String message) {
        JsonObject request;
        try {
            request = JsonParser.parseString(message).getAsJsonObject();
        } catch (RuntimeException e) {
            return null;
        }
        JsonElement id = request.get("id");
        String action = request.has("action") && request.get("action").isJsonPrimitive()
                ? request.get("action").getAsString() : "";
        JsonObject payload = request.has("payload") && request.get("payload").isJsonObject()
                ? request.getAsJsonObject("payload") : new JsonObject();
        if (action.isEmpty()) return null;
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            JsonObject reply = new JsonObject();
            reply.add("id", id == null ? JsonNull.INSTANCE : id);
            try {
                JsonElement data = service.dispatch(action, payload, project);
                reply.addProperty("ok", true);
                reply.add("data", data == null ? JsonNull.INSTANCE : data);
            } catch (HeyBoxApiException e) {
                reply.addProperty("ok", false);
                reply.addProperty("error", e.getMessage() == null ? "请求失败" : e.getMessage());
                reply.addProperty("kind", e.getKind().name().toLowerCase(Locale.ROOT));
            } catch (Throwable t) {
                LOG.warn("HeyBox request failed: " + action, t);
                reply.addProperty("ok", false);
                reply.addProperty("error", "插件内部错误：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                reply.addProperty("kind", "internal");
            }
            sendRaw("window.__heyboxReceive && window.__heyboxReceive(" + GSON.toJson(reply.toString()) + ")");
        });
        return null;
    }

    // ─── 桥接：Java → JS ───

    private void injectBridge() {
        if (disposed.get()) return;
        try {
            String inject = jsQuery.inject("msg");
            String script = "window.__heyboxSend = function(msg){ " + inject + " };"
                    + " if (window.__heyboxBoot) { window.__heyboxBoot(); }";
            executeJs(script);
            pageReady = true;
            flushPendingEvents();
        } catch (RuntimeException e) {
            LOG.warn("Failed to inject HeyBox bridge", e);
        }
    }

    private void executeJs(String script) {
        if (disposed.get()) return;
        try {
            browser.getCefBrowser().executeJavaScript(script, HtmlAssets.BASE_URL, 0);
        } catch (RuntimeException e) {
            LOG.debug("executeJavaScript failed", e);
        }
    }

    private void sendRaw(String script) {
        ApplicationManager.getApplication().invokeLater(() -> executeJs(script), ModalityState.any());
    }

    /** 推送事件（设置变更、导航等）到页面；页面尚未就绪时先缓存。 */
    public void pushEvent(@NotNull JsonObject event) {
        if (disposed.get()) return;
        String code = "window.__heyboxReceive && window.__heyboxReceive(" + GSON.toJson(event.toString()) + ")";
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed.get()) return;
            if (!pageReady) {
                synchronized (pendingEvents) {
                    pendingEvents.addLast(event);
                }
                return;
            }
            executeJs(code);
        }, ModalityState.any());
    }

    private void flushPendingEvents() {
        java.util.List<JsonObject> events;
        synchronized (pendingEvents) {
            events = new java.util.ArrayList<>(pendingEvents);
            pendingEvents.clear();
        }
        for (JsonObject event : events) {
            executeJs("window.__heyboxReceive && window.__heyboxReceive(" + GSON.toJson(event.toString()) + ")");
        }
    }

    /** 从通知点击等 Java 侧入口触发页面导航（如切换到消息中心）。 */
    public void navigateFromJava(@NotNull String target) {
        JsonObject event = new JsonObject();
        event.addProperty("type", "navigate");
        event.addProperty("target", target);
        pushEvent(event);
    }

    // ─── 设置变更 ───

    private void onSettingsChanged() {
        if (disposed.get()) return;
        JsonObject event = new JsonObject();
        event.addProperty("type", "settings");
        event.add("data", service.getInitData());
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed.get()) return;
            updateWindowName();
            if (!pageReady) {
                synchronized (pendingEvents) {
                    pendingEvents.removeIf(existing -> "settings".equals(existing.has("type") ? existing.get("type").getAsString() : ""));
                    pendingEvents.addLast(event);
                }
                return;
            }
            executeJs("window.__heyboxReceive && window.__heyboxReceive(" + GSON.toJson(event.toString()) + ")");
        }, ModalityState.any());
    }

    private void updateWindowName() {
        String name = settings.getState().stealthMode ? "README.md" : "HeyBox";
        try {
            content.setDisplayName(name);
            toolWindow.setTitle(name);
            toolWindow.setStripeTitle(name);
        } catch (RuntimeException ignored) {
            // 内容尚未加入 ContentManager 时忽略。
        }
    }

    @Override
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) return;
        settings.removeListener(settingsListener);
        service.unregisterPanel(this);
        try {
            jsQuery.dispose();
        } catch (RuntimeException ignored) {
        }
        try {
            browser.dispose();
        } catch (RuntimeException ignored) {
        }
    }
}
