package com.heybox.idea.settings;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 插件持久化配置（application 级，保存在 IDE 配置目录 options/heybox-idea.xml）。
 *
 * <p>Cookie 不写入该明文配置，而是存放在 IDE 的 PasswordSafe 安全存储中。
 */
@State(name = "HeyBoxSettings", storages = @Storage("heybox-idea.xml"))
public final class HeyBoxSettings implements PersistentStateComponent<HeyBoxSettings.State> {

    /** 可被 XML 序列化的配置与本地状态。 */
    public static final class State {
        /** 是否在正文与预览中直接显示图片；默认关闭（需求要求的配置项）。 */
        public boolean showImages = false;
        /** 隐身模式：标题伪装为 README.md，隐藏头像与点赞数。 */
        public boolean stealthMode = false;
        /** 简约模式：列表隐藏点赞/评论等社交数据，仅显示标题。 */
        public boolean minimalMode = false;
        /** auto / dark / light。 */
        public String theme = "auto";
        /** HTTP/HTTPS 代理，例如 http://127.0.0.1:7890；留空直连。 */
        public String proxy = "";
        /** 留空则自动生成并持久化。 */
        public String deviceId = "";
        /** 小黑盒用户 ID，通常从 Cookie 自动提取。 */
        public String heyboxId = "";
        /** 网页 API 兼容版本；留空由服务端协商。 */
        public String webVersion = "2.5";
        /** 消息轮询提醒开关。 */
        public boolean notifyEnabled = true;

        public long lastPostId = 0;
        public ArrayList<HistoryEntry> history = new ArrayList<>();
        public HashMap<String, Integer> readPositions = new HashMap<>();
        public ArrayList<String> seenMsgIds = new ArrayList<>();
        public long notificationBaselineAt = 0;
    }

    /** 一条阅读历史。 */
    public static final class HistoryEntry {
        public String id = "";
        public String title = "";
        public long readAt = 0;

        public HistoryEntry() {
        }

        public HistoryEntry(String id, String title, long readAt) {
            this.id = id;
            this.title = title;
            this.readAt = readAt;
        }
    }

    private State state = new State();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static HeyBoxSettings getInstance() {
        return ApplicationManager.getApplication().getService(HeyBoxSettings.class);
    }

    @Override
    public @NotNull State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State state) {
        this.state = state;
        // 兼容手工编辑或旧版本配置中的空值。
        if (this.state.history == null) this.state.history = new ArrayList<>();
        if (this.state.readPositions == null) this.state.readPositions = new HashMap<>();
        if (this.state.seenMsgIds == null) this.state.seenMsgIds = new ArrayList<>();
        if (this.state.theme == null) this.state.theme = "auto";
        if (this.state.proxy == null) this.state.proxy = "";
        if (this.state.deviceId == null) this.state.deviceId = "";
        if (this.state.heyboxId == null) this.state.heyboxId = "";
        if (this.state.webVersion == null) this.state.webVersion = "2.5";
    }

    public void addListener(@NotNull Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(@NotNull Runnable listener) {
        listeners.remove(listener);
    }

    /** 配置或登录态变化后通知所有监听者（配置页、工具窗口）。 */
    public void fireChanged() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // 单个监听者异常不影响其他界面刷新。
            }
        }
    }

    /** 生效的设备 ID：优先使用用户配置值，否则使用已持久化的随机值，首次访问时生成。 */
    public String effectiveDeviceId() {
        String configured = state.deviceId == null ? "" : state.deviceId.trim();
        if (!configured.isEmpty()) return configured;
        if (state.deviceId == null || state.deviceId.trim().isEmpty()) {
            // 用户配置与自动生成值共用字段：空值表示尚未生成。
            state.deviceId = generateDeviceId();
        }
        return state.deviceId;
    }

    private static String generateDeviceId() {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) sb.append(Integer.toHexString(random.nextInt(16)));
        return sb.toString();
    }

    // ─── Cookie：保存在 IDE 安全存储（PasswordSafe），不写入明文 XML ───

    private static CredentialAttributes cookieAttributes() {
        return new CredentialAttributes(CredentialAttributesKt.generateServiceName("HeyBox Forum", "heybox.cookie"));
    }

    public @Nullable String getStoredCookie() {
        try {
            Credentials credentials = PasswordSafe.getInstance().get(cookieAttributes());
            if (credentials == null) return null;
            String password = credentials.getPasswordAsString();
            return password == null || password.isBlank() ? null : password;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public void storeCookie(@Nullable String cookie) {
        try {
            CredentialAttributes attributes = cookieAttributes();
            if (cookie == null || cookie.isBlank()) {
                PasswordSafe.getInstance().set(attributes, null);
            } else {
                PasswordSafe.getInstance().set(attributes, new Credentials("heybox", cookie));
            }
        } catch (RuntimeException ignored) {
            // PasswordSafe 不可用时仅本次会话保持登录。
        }
    }
}
