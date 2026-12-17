package com.heybox.idea.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.heybox.idea.HeyBoxPanel;
import com.heybox.idea.settings.HeyBoxConfigurable;
import com.heybox.idea.settings.HeyBoxSettings;
import com.intellij.ide.BrowserUtil;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.openapi.ide.CopyPasteManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 插件核心服务（application 级）：聚合 API 客户端、界面 RPC 分发、登录会话、阅读历史与消息提醒轮询。
 */
@Service(Service.Level.APP)
public final class HeyBoxService implements Disposable {

    private final HeyBoxSettings settings;
    private final HeyBoxClient client;
    private final List<HeyBoxPanel> panels = new CopyOnWriteArrayList<>();
    private final ScheduledFuture<?> pollFuture;
    private final ReentrantLock pollLock = new ReentrantLock();

    private volatile HeyBoxClient.QrLoginSession loginSession;
    private volatile boolean disposed;
    private volatile int lastUnreadCount;

    public HeyBoxService() {
        this(HeyBoxSettings.getInstance());
    }

    /** 供离线测试构造独立的服务实例。 */
    public HeyBoxService(HeyBoxSettings settings) {
        this.settings = settings;
        this.client = new HeyBoxClient(settings);
        client.refreshCookie();
        this.pollFuture = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay(this::safePollMessages, 30, 180, TimeUnit.SECONDS);
    }

    public HeyBoxClient getClient() {
        return client;
    }

    public HeyBoxSettings getSettings() {
        return settings;
    }

    // ─── 界面面板注册 ───

    public void registerPanel(@NotNull HeyBoxPanel panel) {
        panels.add(panel);
    }

    public void unregisterPanel(@NotNull HeyBoxPanel panel) {
        panels.remove(panel);
    }

    // ─── 设置与初始化数据 ───

    public JsonObject getInitData() {
        HeyBoxSettings.State stored = settings.getState();
        JsonObject root = new JsonObject();
        JsonObject s = new JsonObject();
        s.addProperty("showImages", stored.showImages);
        s.addProperty("stealthMode", stored.stealthMode);
        s.addProperty("minimalMode", stored.minimalMode);
        s.addProperty("theme", stored.theme == null ? "auto" : stored.theme);
        s.addProperty("notifyEnabled", stored.notifyEnabled);
        s.addProperty("proxy", stored.proxy == null ? "" : stored.proxy);
        s.addProperty("webVersion", stored.webVersion == null ? "" : stored.webVersion);
        root.add("settings", s);
        root.addProperty("loggedIn", client.hasCookie());
        root.addProperty("version", "0.1.0");
        root.addProperty("unread", lastUnreadCount);
        root.addProperty("lastPostId", stored.lastPostId);

        JsonArray history = new JsonArray();
        for (HeyBoxSettings.HistoryEntry entry : stored.history) {
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.id);
            item.addProperty("title", entry.title);
            item.addProperty("readAt", entry.readAt);
            history.add(item);
        }
        root.add("history", history);
        return root;
    }

    // ─── 阅读历史与进度 ───

    private void recordRead(String linkId, String title) {
        HeyBoxSettings.State stored = settings.getState();
        stored.history.removeIf(entry -> linkId.equals(entry.id));
        stored.history.add(0, new HeyBoxSettings.HistoryEntry(linkId,
                title == null || title.isEmpty() ? "无标题" : title, System.currentTimeMillis()));
        while (stored.history.size() > 50) stored.history.remove(stored.history.size() - 1);
        try {
            stored.lastPostId = Long.parseLong(linkId.trim());
        } catch (NumberFormatException e) {
            stored.lastPostId = 0;
        }
        Set<String> recentIds = new HashSet<>();
        for (HeyBoxSettings.HistoryEntry entry : stored.history) recentIds.add(entry.id);
        stored.readPositions.keySet().removeIf(id -> !recentIds.contains(id));
    }

    private int getReadPosition(String linkId) {
        Integer value = settings.getState().readPositions.get(linkId);
        return value != null && value > 0 ? value : 0;
    }

    // ─── RPC 分发 ───

    /**
     * 处理前端发来的一个 RPC 请求。方法在工作线程中执行，返回值会作为 data 回传。
     *
     * @param action  动作名
     * @param payload 参数对象（可为空）
     * @param project 触发请求的 IDE 项目，可为空
     */
    public JsonElement dispatch(String action, JsonObject payload, @Nullable Project project) {
        JsonObject p = payload == null ? new JsonObject() : payload;
        switch (action) {
            case "init":
                return getInitData();
            case "feed":
                return client.getFeed(intValue(p, "offset", 0), str(p, "pull"));
            case "topics":
                return client.getTopicCategories();
            case "topicFeeds": {
                long topicId = longValue(p, "topicId", 0);
                if (topicId <= 0) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "缺少话题 ID", false);
                return client.getTopicFeeds(topicId, intValue(p, "offset", 0), intValue(p, "limit", 30));
            }
            case "search": {
                String query = str(p, "q").trim();
                if (query.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "请输入搜索关键词", false);
                return client.searchPosts(query, intValue(p, "offset", 0), intValue(p, "limit", 30));
            }
            case "favourites": {
                HeyBoxClient.FavouritesPage page = client.getFavouriteLinks(intValue(p, "offset", 0), intValue(p, "limit", 30));
                JsonObject out = new JsonObject();
                out.add("links", page.links);
                out.addProperty("hasMore", page.hasMore);
                return out;
            }
            case "messages":
                return loadMessagePage(str(p, "section"), intValue(p, "offset", 0), str(p, "cursor"));
            case "postTree": {
                String linkId = str(p, "linkId").trim();
                if (linkId.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "缺少帖子 ID", false);
                boolean record = boolValue(p, "record", true);
                JsonObject tree = client.getPostTree(linkId, intValue(p, "offset", 0), intValue(p, "limit", 20), null);
                if (record) {
                    JsonObject link = tree.getAsJsonObject("link");
                    recordRead(linkId, str(link, "title"));
                }
                JsonObject out = new JsonObject();
                out.add("tree", tree);
                out.addProperty("readPosition", record ? getReadPosition(linkId) : 0);
                return out;
            }
            case "subComments": {
                String rootId = str(p, "rootId").trim();
                if (rootId.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "缺少评论 ID", false);
                return client.getSubComments(rootId, str(p, "lastval"));
            }
            case "saveReadPosition": {
                String linkId = str(p, "linkId").trim();
                int position = Math.max(0, intValue(p, "position", 0));
                if (!linkId.isEmpty()) {
                    synchronized (settings.getState()) {
                        settings.getState().readPositions.put(linkId, position);
                    }
                }
                return new JsonObject();
            }
            case "favourite":
                return toggleFavourite(str(p, "linkId").trim());
            case "originalImage": {
                String url = str(p, "url").trim();
                if (!isHttpUrl(url)) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "不支持的图片地址", false);
                JsonObject out = new JsonObject();
                out.addProperty("url", client.getOriginalImageUrl(url));
                return out;
            }
            case "startQrLogin": {
                HeyBoxClient.QrLoginSession session = client.startQrLogin();
                loginSession = session;
                JsonObject out = new JsonObject();
                out.addProperty("qrDataUrl", QrCodes.toDataUrl(session.qrContent));
                out.addProperty("remainingSeconds", Math.max(0, (session.expiresAt - System.currentTimeMillis() + 999) / 1000));
                return out;
            }
            case "pollQrLogin":
                return pollQrLogin();
            case "submitCookie":
                return submitCookie(str(p, "cookie"));
            case "logout":
                logout();
                return new JsonObject();
            case "updateSettings":
                return updateSettings(p);
            case "history": {
                JsonObject out = getInitData();
                return out;
            }
            case "openSettings":
                if (project != null && !project.isDisposed()) {
                    ApplicationManager.getApplication().invokeLater(
                            () -> ShowSettingsUtil.getInstance().showSettingsDialog(project, HeyBoxConfigurable.class),
                            ModalityState.defaultModalityState());
                }
                return new JsonObject();
            case "openBrowser": {
                String url = str(p, "url").trim();
                if (!isHttpUrl(url)) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "不支持的链接", false);
                BrowserUtil.browse(url);
                return new JsonObject();
            }
            case "copy": {
                String text = str(p, "text");
                if (!text.isEmpty()) CopyPasteManager.getInstance().setContents(new StringSelection(text));
                return new JsonObject();
            }
            default:
                throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "未知操作：" + action, false);
        }
    }

    private JsonObject toggleFavourite(String linkId) {
        if (linkId.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "缺少帖子 ID", false);
        boolean wasFavourited = isFavouritedOnServer(linkId);
        client.favouritePost(linkId);
        JsonObject out = new JsonObject();
        out.addProperty("favourited", !wasFavourited);
        out.addProperty("wasFavourited", wasFavourited);
        return out;
    }

    /** 扫描服务端收藏夹确认收藏状态；无法完整读取时宁可中止也不猜测。 */
    private boolean isFavouritedOnServer(String linkId) {
        int offset = 0;
        boolean hasMore = true;
        for (int page = 0; page < 50 && hasMore; page++) {
            HeyBoxClient.FavouritesPage result = client.getFavouriteLinks(offset, 50);
            for (JsonElement element : result.links) {
                if (element.isJsonObject()) {
                    String id = str(element.getAsJsonObject(), "linkid");
                    if (linkId.equals(id)) return true;
                }
            }
            int size = result.links.size();
            offset += size;
            hasMore = result.hasMore && size > 0;
        }
        if (hasMore) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "收藏列表未能完整加载，无法确认服务端收藏状态", false);
        }
        return false;
    }

    private JsonObject pollQrLogin() {
        HeyBoxClient.QrLoginSession session = loginSession;
        if (session == null) {
            JsonObject out = new JsonObject();
            out.addProperty("state", "failed");
            out.addProperty("message", "扫码会话已结束，请刷新二维码");
            out.addProperty("remainingSeconds", 0);
            return out;
        }
        HeyBoxClient.QrLoginStatus status = client.pollQrLogin(session);
        JsonObject out = new JsonObject();
        out.addProperty("state", status.state.name().toLowerCase(Locale.ROOT));
        out.addProperty("message", status.message);
        out.addProperty("remainingSeconds", status.remainingSeconds);
        if (status.state == HeyBoxClient.QrState.SUCCESS && status.cookie != null) {
            loginSession = null;
            saveLoginCookie(status.cookie);
            out.addProperty("nickname", status.nickname == null ? "" : status.nickname);
            AppExecutorUtil.getAppExecutorService().execute(() -> {
                try {
                    settings.fireChanged();
                } catch (RuntimeException ignored) {
                }
                safePollMessages();
            });
        } else if (status.state == HeyBoxClient.QrState.EXPIRED || status.state == HeyBoxClient.QrState.FAILED) {
            loginSession = null;
        }
        return out;
    }

    private void saveLoginCookie(String cookie) {
        settings.storeCookie(cookie);
        client.setCookie(cookie);
        String heyboxId = HeyBoxClient.extractHeyboxId(cookie);
        if (!heyboxId.isEmpty()) settings.getState().heyboxId = heyboxId;
    }

    private JsonObject submitCookie(String rawCookie) {
        String next = rawCookie == null ? "" : rawCookie.trim();
        if (!HeyBoxClient.validateCookie(next)) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "Cookie 格式无效，需要包含 heybox_id 或 x_xhh_tokenid", false);
        }
        String previous = client.getCookie();
        client.setCookie(next);
        String warning = "";
        try {
            client.getFavouriteLinks(0, 1);
        } catch (HeyBoxApiException e) {
            if (e.isAuthentication()) {
                client.setCookie(previous);
                throw new HeyBoxApiException(HeyBoxApiException.Kind.AUTHENTICATION, "Cookie 已失效，请重新获取后再试。", false);
            }
            warning = "Cookie 已保存，但暂时无法验证：" + e.getMessage();
        }
        settings.storeCookie(next);
        String heyboxId = HeyBoxClient.extractHeyboxId(next);
        if (!heyboxId.isEmpty()) settings.getState().heyboxId = heyboxId;
        settings.fireChanged();
        AppExecutorUtil.getAppExecutorService().execute(this::safePollMessages);
        JsonObject out = new JsonObject();
        out.addProperty("warning", warning);
        return out;
    }

    private void logout() {
        loginSession = null;
        settings.storeCookie(null);
        client.clearCookie();
        settings.getState().heyboxId = "";
        lastUnreadCount = 0;
        settings.fireChanged();
    }

    private JsonObject updateSettings(JsonObject patch) {
        HeyBoxSettings.State stored = settings.getState();
        if (patch.has("showImages")) stored.showImages = boolValue(patch, "showImages", stored.showImages);
        if (patch.has("stealthMode")) stored.stealthMode = boolValue(patch, "stealthMode", stored.stealthMode);
        if (patch.has("minimalMode")) stored.minimalMode = boolValue(patch, "minimalMode", stored.minimalMode);
        if (patch.has("notifyEnabled")) stored.notifyEnabled = boolValue(patch, "notifyEnabled", stored.notifyEnabled);
        if (patch.has("theme")) {
            String theme = str(patch, "theme");
            if (theme.equals("auto") || theme.equals("dark") || theme.equals("light")) stored.theme = theme;
        }
        if (patch.has("proxy")) stored.proxy = str(patch, "proxy").trim();
        if (patch.has("webVersion")) stored.webVersion = str(patch, "webVersion").trim();
        settings.fireChanged();
        // 返回给调用方的最新状态；其他面板由设置监听器推送。
        return getInitData();
    }

    // ─── 消息中心 ───

    private JsonObject loadMessagePage(String section, int offset, String cursor) {
        String kind = section.isEmpty() ? "comment" : section;
        JsonArray entries = new JsonArray();
        String nextCursor = cursor;
        boolean hasMore;
        if ("official".equals(kind)) {
            JsonObject result = client.getOfficialMessages(offset, 20, cursor);
            JsonArray messages = arrayOrEmpty(result.get("messages"));
            List<String> timestamps = new ArrayList<>();
            for (int i = 0; i < messages.size(); i++) {
                JsonElement element = messages.get(i);
                if (element == null || !element.isJsonObject()) continue;
                JsonObject msg = element.getAsJsonObject();
                entries.add(normalizeOfficial(msg, i));
                String stamp = str(msg, "timestamp");
                if (!stamp.isEmpty()) timestamps.add(stamp);
            }
            String lastval = str(result, "lastval");
            nextCursor = !lastval.isEmpty() ? lastval : (timestamps.isEmpty() ? "" : timestamps.get(timestamps.size() - 1));
            Boolean flag = MessageState.hasNextPage(result.has("has_next") ? result.get("has_next") : result.get("has_more"));
            hasMore = flag != null ? flag : !messages.isEmpty() && !nextCursor.equals(cursor);
        } else if ("discount".equals(kind)) {
            JsonObject result = client.getDiscountMessages(offset, cursor);
            JsonArray messages = arrayOrEmpty(result.get("msg_list"));
            for (int i = 0; i < messages.size(); i++) {
                JsonElement element = messages.get(i);
                if (element == null || !element.isJsonObject()) continue;
                entries.add(normalizeDiscount(element.getAsJsonObject(), i));
            }
            nextCursor = str(result, "last_timestamp");
            Boolean flag = MessageState.hasNextPage(result.has("has_next") ? result.get("has_next") : result.get("has_more"));
            hasMore = flag != null ? flag : !messages.isEmpty() && !nextCursor.equals(cursor);
        } else {
            String interaction = switch (kind) {
                case "award", "follow", "mention" -> kind;
                default -> "comment";
            };
            JsonObject result = client.getInteractionMessages(interaction, offset, 20);
            JsonArray messages = arrayOrEmpty(result.get("messages"));
            for (int i = 0; i < messages.size(); i++) {
                JsonElement element = messages.get(i);
                if (element == null || !element.isJsonObject()) continue;
                entries.add(normalizeInteraction(interaction, element.getAsJsonObject(), i));
            }
            Boolean flag = MessageState.hasNextPage(result.has("has_next") ? result.get("has_next") : result.get("has_more"));
            hasMore = flag != null ? flag : entries.size() == 20;
        }
        JsonObject out = new JsonObject();
        out.add("entries", entries);
        out.addProperty("cursor", nextCursor == null ? "" : nextCursor);
        out.addProperty("hasMore", hasMore && entries.size() > 0);
        return out;
    }

    private static JsonArray arrayOrEmpty(JsonElement value) {
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    private static JsonObject normalizeInteraction(String section, JsonObject message, int index) {
        String user = "";
        JsonElement userAs = message.get("user_as");
        if (userAs != null && userAs.isJsonArray() && userAs.getAsJsonArray().size() > 0) {
            List<String> names = new ArrayList<>();
            for (JsonElement element : userAs.getAsJsonArray()) {
                if (element.isJsonObject()) {
                    String name = firstNonEmpty(str(element.getAsJsonObject(), "nickname"), str(element.getAsJsonObject(), "username"));
                    if (!name.isEmpty()) names.add(name);
                }
            }
            if (!names.isEmpty()) user = String.join("、", names) + "等";
        }
        if (user.isEmpty() && message.has("user_a") && message.get("user_a").isJsonObject()) {
            JsonObject userA = message.getAsJsonObject("user_a");
            user = firstNonEmpty(str(userA, "nickname"), str(userA, "username"));
        }
        if (user.isEmpty()) user = "小黑盒用户";
        String text = firstNonEmpty(str(message, "text"), str(message, "comment_a_text"), "新消息").replaceAll("\\s+", " ").trim();
        String linkId = "";
        if (message.has("link") && message.get("link").isJsonObject()) linkId = str(message.getAsJsonObject("link"), "linkid");
        linkId = firstNonEmpty(linkId, str(message, "link_id"), str(message, "linkid"));
        long stamp = longValue(message, "timestamp", longValue(message, "create_at", 0));
        String id = firstNonEmpty(str(message, "message_id"), section + "-" + stamp + "-" + index + "-" + text);
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("title", user + ": " + text);
        entry.addProperty("detail", formatTime(stamp));
        entry.addProperty("timestamp", stamp);
        entry.addProperty("linkId", linkId);
        entry.addProperty("unread", MessageState.isUnread(message));
        return entry;
    }

    private static JsonObject normalizeOfficial(JsonObject message, int index) {
        long stamp = longValue(message, "timestamp", 0);
        String titleText = firstNonEmpty(str(message, "title"), str(message, "text"), "官方消息").replaceAll("\\s+", " ").trim();
        String sender = firstNonEmpty(str(message, "sender_name"), "小黑盒官方");
        String id = firstNonEmpty(str(message, "message_id"), "official-" + stamp + "-" + index + "-" + titleText);
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("title", sender + ": " + titleText);
        entry.addProperty("detail", formatTime(stamp));
        entry.addProperty("timestamp", stamp);
        entry.addProperty("unread", MessageState.isUnread(message));
        return entry;
    }

    private static JsonObject normalizeDiscount(JsonObject message, int index) {
        long stamp = longValue(message, "timestamp", 0);
        List<String> games = new ArrayList<>();
        JsonElement gameList = message.get("game_list");
        if (gameList != null && gameList.isJsonArray()) {
            for (JsonElement element : gameList.getAsJsonArray()) {
                if (element.isJsonObject()) {
                    String name = str(element.getAsJsonObject(), "name");
                    if (!name.isEmpty()) games.add(name);
                }
            }
        }
        String summary = firstNonEmpty(str(message, "description"), String.join("、", games), "游戏优惠").replaceAll("\\s+", " ").trim();
        String detail = firstNonEmpty(str(message, "datetime"), formatTime(stamp));
        String id = "discount-" + stamp + "-" + index + "-" + summary;
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("title", summary);
        entry.addProperty("detail", detail);
        entry.addProperty("timestamp", stamp);
        entry.addProperty("unread", MessageState.isUnread(message));
        return entry;
    }

    private static String formatTime(long timestamp) {
        if (timestamp <= 0) return "";
        long millis = timestamp < 10_000_000_000L ? timestamp * 1000 : timestamp;
        java.time.format.DateTimeFormatter formatter = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
                .withZone(java.time.ZoneId.systemDefault());
        return formatter.format(java.time.Instant.ofEpochMilli(millis));
    }

    // ─── 消息轮询提醒 ───

    private static final class PolledNotification {
        String id;
        String title;
        String detail;
        String linkId = "";
        long timestamp;
        MessageState.ReadState readState = MessageState.ReadState.UNKNOWN;
        String section = "";
    }

    private static long notificationTimestamp(long value) {
        if (value <= 0) return 0;
        return value < 10_000_000_000L ? value * 1000 : value;
    }

    private void safePollMessages() {
        if (disposed) return;
        if (!pollLock.tryLock()) return;
        try {
            pollMessages();
        } catch (Throwable ignored) {
            // 轮询失败不影响主流程；下一轮继续。
        } finally {
            pollLock.unlock();
        }
    }

    private void pollMessages() {
        if (!client.hasCookie() || !settings.getState().notifyEnabled) {
            lastUnreadCount = 0;
            return;
        }
        List<PolledNotification> all = new ArrayList<>();
        boolean authFailed = false;
        for (String kind : new String[]{"comment", "award", "follow", "mention"}) {
            try {
                JsonObject result = client.getInteractionMessages(kind, 0, 10);
                JsonArray messages = arrayOrEmpty(result.get("messages"));
                for (int i = 0; i < messages.size(); i++) {
                    if (!messages.get(i).isJsonObject()) continue;
                    JsonObject msg = messages.get(i).getAsJsonObject();
                    PolledNotification n = new PolledNotification();
                    n.section = kind;
                    String user = "";
                    if (msg.has("user_a") && msg.get("user_a").isJsonObject()) {
                        user = firstNonEmpty(str(msg.getAsJsonObject("user_a"), "nickname"), str(msg.getAsJsonObject("user_a"), "username"));
                    }
                    if (user.isEmpty()) user = "小黑盒用户";
                    String detail = firstNonEmpty(str(msg, "text"), str(msg, "comment_a_text"), "新消息").replaceAll("\\s+", " ").trim();
                    n.id = firstNonEmpty(str(msg, "message_id"), "interaction-" + kind + "-" + i + "-" + notificationTimestamp(longValue(msg, "timestamp", longValue(msg, "create_at", 0))) + "-" + detail);
                    n.title = user;
                    n.detail = detail;
                    if (msg.has("link") && msg.get("link").isJsonObject()) n.linkId = str(msg.getAsJsonObject("link"), "linkid");
                    n.linkId = firstNonEmpty(n.linkId, str(msg, "link_id"), str(msg, "linkid"));
                    n.timestamp = notificationTimestamp(longValue(msg, "timestamp", longValue(msg, "create_at", 0)));
                    n.readState = MessageState.getReadState(msg);
                    all.add(n);
                }
            } catch (HeyBoxApiException e) {
                if (e.isAuthentication() || e.isCaptcha()) {
                    authFailed = true;
                    break;
                }
            }
        }
        if (!authFailed) {
            try {
                JsonObject result = client.getOfficialMessages(0, 10, "");
                JsonArray messages = arrayOrEmpty(result.get("messages"));
                for (int i = 0; i < messages.size(); i++) {
                    if (!messages.get(i).isJsonObject()) continue;
                    JsonObject msg = messages.get(i).getAsJsonObject();
                    PolledNotification n = new PolledNotification();
                    n.section = "official";
                    n.title = firstNonEmpty(str(msg, "sender_name"), "小黑盒官方");
                    n.detail = firstNonEmpty(str(msg, "title"), str(msg, "text"), "官方消息").replaceAll("\\s+", " ").trim();
                    n.timestamp = notificationTimestamp(longValue(msg, "timestamp", 0));
                    n.id = firstNonEmpty(str(msg, "message_id"), "official-" + n.timestamp + "-" + i + "-" + n.detail);
                    n.readState = MessageState.getReadState(msg);
                    all.add(n);
                }
            } catch (HeyBoxApiException e) {
                if (e.isAuthentication() || e.isCaptcha()) authFailed = true;
            }
        }
        if (!authFailed) {
            try {
                JsonObject result = client.getDiscountMessages(0, "");
                JsonArray messages = arrayOrEmpty(result.get("msg_list"));
                for (int i = 0; i < messages.size(); i++) {
                    if (!messages.get(i).isJsonObject()) continue;
                    JsonObject msg = messages.get(i).getAsJsonObject();
                    PolledNotification n = new PolledNotification();
                    n.section = "discount";
                    n.title = "游戏优惠";
                    List<String> games = new ArrayList<>();
                    JsonElement gameList = msg.get("game_list");
                    if (gameList != null && gameList.isJsonArray()) {
                        for (JsonElement element : gameList.getAsJsonArray()) {
                            if (element.isJsonObject()) {
                                String name = str(element.getAsJsonObject(), "name");
                                if (!name.isEmpty()) games.add(name);
                            }
                        }
                    }
                    n.detail = firstNonEmpty(str(msg, "description"), String.join("、", games), "已关注游戏有新的优惠").replaceAll("\\s+", " ").trim();
                    n.timestamp = notificationTimestamp(longValue(msg, "timestamp", 0));
                    n.id = "discount-" + n.timestamp + "-" + i + "-" + n.detail;
                    n.readState = MessageState.getReadState(msg);
                    all.add(n);
                }
            } catch (HeyBoxApiException e) {
                if (e.isAuthentication() || e.isCaptcha()) authFailed = true;
            }
        }
        if (authFailed) {
            lastUnreadCount = 0;
            return;
        }

        HeyBoxSettings.State stored = settings.getState();
        if (stored.notificationBaselineAt <= 0) stored.notificationBaselineAt = System.currentTimeMillis();
        long baseline = stored.notificationBaselineAt;

        Set<String> seen = new LinkedHashSet<>(stored.seenMsgIds);
        List<PolledNotification> unread = new ArrayList<>();
        for (PolledNotification n : all) {
            boolean isUnread = n.readState == MessageState.ReadState.UNREAD
                    || (n.readState == MessageState.ReadState.UNKNOWN && n.timestamp > baseline);
            if (isUnread) unread.add(n);
        }
        List<PolledNotification> fresh = new ArrayList<>();
        for (PolledNotification n : unread) if (!seen.contains(n.id)) fresh.add(n);
        lastUnreadCount = unread.size();
        if (fresh.isEmpty()) return;

        for (PolledNotification n : fresh) seen.add(n.id);
        List<String> trimmed = new ArrayList<>(seen);
        while (trimmed.size() > 400) trimmed.remove(0);
        stored.seenMsgIds = new ArrayList<>(trimmed);

        PolledNotification first = fresh.get(0);
        notifyNewMessages(fresh.size(), first.title, first.detail);
    }

    private void notifyNewMessages(int count, String title, String detail) {
        Project[] projects = ProjectManager.getInstance().getOpenProjects();
        if (projects.length == 0) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            try {
                Notification notification = NotificationGroupManager.getInstance()
                        .getNotificationGroup("HeyBox")
                        .createNotification("小黑盒有 " + count + " 条新消息", title + (detail.isEmpty() ? "" : "：" + detail),
                                NotificationType.INFORMATION);
                notification.addAction(NotificationAction.createSimple("查看消息", this::openMessagesFromNotification));
                notification.notify(projects[0]);
            } catch (RuntimeException ignored) {
                // 通知组不可用时静默忽略。
            }
        }, ModalityState.defaultModalityState());
    }

    /** 点击通知后打开 HeyBox 工具窗口并切到消息中心。 */
    public void openMessagesFromNotification() {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (HeyBoxPanel panel : panels) {
                Project project = panel.getProject();
                if (project == null || project.isDisposed()) continue;
                ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow("HeyBox");
                if (toolWindow != null) toolWindow.show(() -> panel.navigateFromJava("messages"));
            }
        }, ModalityState.defaultModalityState());
    }

    // ─── 工具函数 ───

    private static String str(JsonObject obj, String key) {
        if (obj == null) return "";
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return "";
        return el.getAsString();
    }

    private static int intValue(JsonObject obj, String key, int fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            return (int) Double.parseDouble(el.getAsString().trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long longValue(JsonObject obj, String key, long fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            return (long) Double.parseDouble(el.getAsString().trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean boolValue(JsonObject obj, String key, boolean fallback) {
        if (obj == null) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            return el.getAsBoolean();
        } catch (RuntimeException e) {
            String text = el.getAsString().trim().toLowerCase(Locale.ROOT);
            if (text.equals("true") || text.equals("1")) return true;
            if (text.equals("false") || text.equals("0")) return false;
            return fallback;
        }
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) if (value != null && !value.isEmpty()) return value;
        return "";
    }

    private static boolean isHttpUrl(String value) {
        return value != null && (value.regionMatches(true, 0, "http://", 0, 7) || value.regionMatches(true, 0, "https://", 0, 8));
    }

    @Override
    public void dispose() {
        disposed = true;
        if (pollFuture != null) pollFuture.cancel(true);
        panels.clear();
    }
}
