package com.heybox.idea.core;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.heybox.idea.settings.HeyBoxSettings;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小黑盒 API 客户端（移植自 heybox 参考实现 src/api/client.ts）。
 *
 * <p>负责请求签名、Cookie 登录态、代理、限流/重试、扫码登录与各业务接口。
 * 所有方法都是阻塞的，调用方需在工作线程中执行。
 */
public final class HeyBoxClient {

    private static final String API_BASE = "https://api.xiaoheihe.cn";
    private static final String REFERER = "https://www.xiaoheihe.cn/";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final Gson GSON = new Gson();
    private static final Pattern COOKIE_ID = Pattern.compile("(?:heybox_id|user_heybox_id|heyboxid)=(\\d+)");
    private static final Pattern COOKIE_PAIR = Pattern.compile("^\\s*([^=;\\s]+)=([^;]*)");

    private final HeyBoxSettings settings;
    private volatile String cookie = "";
    private final AtomicInteger sessionGeneration = new AtomicInteger();
    private final Semaphore normalPermits = new Semaphore(4);
    private final Semaphore sensitivePermits = new Semaphore(1);

    private volatile HttpClient cachedClient;
    private volatile String cachedProxyKey;

    public HeyBoxClient(HeyBoxSettings settings) {
        this.settings = settings;
    }

    // ─── 扫码登录模型 ───

    public enum QrState {WAITING, SCANNED, SUCCESS, EXPIRED, FAILED}

    /** 仅保存在插件进程内的扫码会话，绝不发送给界面。 */
    public static final class QrLoginSession {
        public String qrContent = "";
        public long expiresAt = 0;
        public final Map<String, String> pollParams = new LinkedHashMap<>();
        public final Map<String, String> cookies = new LinkedHashMap<>();
    }

    public static final class QrLoginStatus {
        public final QrState state;
        public final String message;
        public final long remainingSeconds;
        public final String cookie;
        public final String nickname;

        QrLoginStatus(QrState state, String message, long remainingSeconds, String cookie, String nickname) {
            this.state = state;
            this.message = message;
            this.remainingSeconds = remainingSeconds;
            this.cookie = cookie;
            this.nickname = nickname;
        }
    }

    // ─── Cookie 与配置 ───

    public void refreshCookie() {
        String stored = settings.getStoredCookie();
        cookie = stored == null ? "" : stored;
    }

    public String getCookie() {
        return cookie;
    }

    public boolean hasCookie() {
        return validateCookie(cookie);
    }

    public void setCookie(String value) {
        String next = value == null ? "" : value.trim();
        if (!next.equals(cookie)) sessionGeneration.incrementAndGet();
        cookie = next;
    }

    public void clearCookie() {
        if (!cookie.isEmpty()) sessionGeneration.incrementAndGet();
        cookie = "";
    }

    /** 格式检查：必须包含任一认证字段。 */
    public static boolean validateCookie(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return false;
        return trimmed.contains("heybox_id=") || trimmed.contains("user_heybox_id=")
                || trimmed.contains("x_xhh_tokenid=") || trimmed.contains("pkey=") || trimmed.contains("user_pkey=");
    }

    /** 从 Cookie 中提取 heybox_id。 */
    public static String extractHeyboxId(String cookieValue) {
        if (cookieValue == null) return "";
        Matcher matcher = COOKIE_ID.matcher(cookieValue);
        return matcher.find() ? matcher.group(1) : "";
    }

    private Map<String, String> commonParams() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("os_type", "web");
        params.put("app", "heybox");
        params.put("client_type", "web");
        params.put("version", "999.0.4");
        params.put("x_client_type", "web");
        params.put("x_app", "heybox_website");
        params.put("heybox_id", settings.getState().heyboxId == null ? "" : settings.getState().heyboxId);
        params.put("x_os_type", "Windows");
        params.put("device_info", "Chrome");
        params.put("device_id", settings.effectiveDeviceId());
        String webVersion = settings.getState().webVersion == null ? "" : settings.getState().webVersion.trim();
        if (!webVersion.isEmpty()) params.put("web_version", webVersion);
        return params;
    }

    private Map<String, String> qrLoginParams() {
        Map<String, String> params = commonParams();
        params.put("app", "web");
        params.put("heybox_id", "");
        params.put("_notip", "true");
        return params;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String buildUrl(String path, Map<String, String> extraParams, Map<String, String> common) {
        Signature.Value signature = Signature.generate(path);
        Map<String, String> params = new LinkedHashMap<>(common);
        params.put("hkey", signature.hkey);
        params.put("_time", String.valueOf(signature.time));
        params.put("nonce", signature.nonce);
        if (extraParams != null) params.putAll(extraParams);
        StringBuilder sb = new StringBuilder(API_BASE).append(path).append('?');
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(enc(entry.getKey())).append('=').append(enc(entry.getValue()));
        }
        return sb.toString();
    }

    private String proxySetting() {
        String proxy = settings.getState().proxy;
        return proxy == null ? "" : proxy.trim();
    }

    private HttpClient httpClient() {
        String proxyKey = proxySetting();
        HttpClient client = cachedClient;
        if (client != null && proxyKey.equals(cachedProxyKey)) return client;
        synchronized (this) {
            if (cachedClient != null && proxyKey.equals(cachedProxyKey)) return cachedClient;
            HttpClient.Builder builder = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(15))
                    .followRedirects(HttpClient.Redirect.NORMAL);
            if (!proxyKey.isEmpty()) {
                URI uri;
                try {
                    uri = URI.create(proxyKey);
                } catch (RuntimeException e) {
                    throw new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, "代理地址无效：" + e.getMessage(), false);
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null) {
                    throw new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, "代理地址无效：仅支持 http:// 或 https:// 地址", false);
                }
                int port = uri.getPort() > 0 ? uri.getPort() : (scheme.equals("https") ? 443 : 80);
                builder.proxy(ProxySelector.of(new InetSocketAddress(uri.getHost(), port)));
            }
            cachedClient = builder.build();
            cachedProxyKey = proxyKey;
            return cachedClient;
        }
    }

    // ─── 底层 HTTP ───

    private static final class RawResponse {
        final int status;
        final String body;
        final Map<String, String> cookies = new LinkedHashMap<>();

        RawResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private RawResponse send(String method, String path, Map<String, String> params, Map<String, String> body,
                             String cookieHeader, boolean anonymous) throws IOException, InterruptedException {
        String url = buildUrl(path, params, anonymous ? qrLoginParams() : commonParams());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15));
        builder.header("User-Agent", USER_AGENT);
        builder.header("Accept", "*/*");
        builder.header("Accept-Language", "zh-CN,zh;q=0.9");
        builder.header("Referer", REFERER);
        builder.header("Origin", "https://www.xiaoheihe.cn");
        if (cookieHeader != null && !cookieHeader.isEmpty()) builder.header("Cookie", cookieHeader);
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8");
            StringBuilder form = new StringBuilder();
            if (body != null) {
                for (Map.Entry<String, String> entry : body.entrySet()) {
                    if (form.length() > 0) form.append('&');
                    form.append(enc(entry.getKey())).append('=').append(enc(entry.getValue()));
                }
            }
            builder.POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        HttpResponse<String> response = httpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        RawResponse raw = new RawResponse(response.statusCode(), response.body() == null ? "" : response.body());
        for (String header : response.headers().allValues("set-cookie")) {
            Matcher matcher = COOKIE_PAIR.matcher(header);
            if (matcher.find()) raw.cookies.put(matcher.group(1), matcher.group(2));
        }
        return raw;
    }

    private static String cookieHeader(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    private HeyBoxApiException translateNetworkError(IOException e) {
        String prefix = proxySetting().isEmpty() ? "直连" : "代理连接";
        if (e instanceof HttpTimeoutException || e instanceof SocketTimeoutException) {
            return new HeyBoxApiException(HeyBoxApiException.Kind.TIMEOUT, prefix + "请求超时，请检查网络或代理设置", true);
        }
        if (e instanceof UnknownHostException) {
            return new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, prefix + "无法解析小黑盒服务器地址，请检查 DNS 或代理设置", true);
        }
        if (e instanceof ConnectException) {
            return new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, prefix + "连接被拒绝，请检查网络或代理设置", true);
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, prefix + "请求失败: " + message, true);
    }

    private void requireCookie() {
        if (!validateCookie(cookie)) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.AUTHENTICATION,
                    "尚未登录小黑盒，请先扫码登录或粘贴 Cookie", false);
        }
    }

    private static boolean isSensitivePath(String path) {
        return "/bbs/app/link/tree".equals(path)
                || "/bbs/app/user/message".equals(path)
                || "/bbs/notify/official_msg_v2/list".equals(path)
                || "/bbs/app/user/discount_message_v2".equals(path);
    }

    private static JsonElement unwrapApiResponse(JsonElement value) {
        if (value == null || !value.isJsonObject()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "服务端返回了无法识别的响应，请稍后重试", false);
        }
        JsonObject obj = value.getAsJsonObject();
        JsonElement statusEl = obj.get("status");
        if (statusEl == null || !statusEl.isJsonPrimitive()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "服务端响应缺少状态字段，请稍后重试", false);
        }
        String status = statusEl.getAsString();
        if ("ok".equals(status)) {
            JsonElement result = obj.get("result");
            return result == null ? JsonNull.INSTANCE : result;
        }
        String msg = "";
        JsonElement msgEl = obj.get("msg");
        if (msgEl != null && msgEl.isJsonPrimitive()) msg = msgEl.getAsString();
        throw HeyBoxApiException.fromStatus(status, msg);
    }

    /**
     * 所有已登录 API 的统一入口：限制并发、对只读请求做指数退避重试、校验会话未被切换。
     */
    private JsonElement request(String method, String path, Map<String, String> params, Map<String, String> body, boolean allowRetry) {
        requireCookie();
        String usedCookie = cookie;
        int generation = sessionGeneration.get();
        boolean sensitive = isSensitivePath(path);
        int maxAttempts = allowRetry ? 3 : 1;
        for (int attempt = 0; ; attempt++) {
            HeyBoxApiException failure;
            Semaphore permits = sensitive ? sensitivePermits : normalPermits;
            boolean acquired = false;
            try {
                permits.acquire();
                acquired = true;
                RawResponse response = send(method, path, params, body, usedCookie, false);
                if (response.status >= 400) throw HeyBoxApiException.fromHttpStatus(response.status);
                JsonElement parsed;
                try {
                    parsed = JsonParser.parseString(response.body);
                } catch (JsonParseException e) {
                    throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE,
                            "解析响应失败: " + truncate(response.body, 200), false);
                }
                if (generation != sessionGeneration.get() || !usedCookie.equals(cookie)) {
                    throw new HeyBoxApiException(HeyBoxApiException.Kind.AUTHENTICATION, "登录状态已变更，请重新执行操作", false);
                }
                return parsed;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, "请求被中断", false);
            } catch (IOException e) {
                failure = translateNetworkError(e);
            } catch (HeyBoxApiException e) {
                failure = e;
            } finally {
                if (acquired) permits.release();
            }
            if (attempt >= maxAttempts - 1 || !failure.isRetryable()) throw failure;
            try {
                Thread.sleep(400L * (1L << attempt));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw failure;
            }
        }
    }

    private JsonElement get(String path, Map<String, String> params) {
        return unwrapApiResponse(request("GET", path, params, null, true));
    }

    private JsonElement post(String path, Map<String, String> body, Map<String, String> params) {
        // POST 的幂等性未由服务端契约保证：不重试，由用户显式重新操作。
        return unwrapApiResponse(request("POST", path, params, body, false));
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static Map<String, String> params(String... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) map.put(keyValues[i], keyValues[i + 1]);
        return map;
    }

    // ─── 数据契约校验 ───

    private static JsonObject requireObject(JsonElement value, String endpoint, String field) {
        if (value == null || !value.isJsonObject()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE,
                    endpoint + "响应缺少或包含无效字段：" + field, false);
        }
        return value.getAsJsonObject();
    }

    private static JsonArray requireArray(JsonElement value, String endpoint, String field) {
        if (value == null || !value.isJsonArray()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE,
                    endpoint + "响应缺少或包含无效字段：" + field, false);
        }
        return value.getAsJsonArray();
    }

    private static String stringField(JsonObject obj, String name) {
        if (obj == null) return "";
        JsonElement el = obj.get(name);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return "";
        return el.getAsString();
    }

    private static boolean hasLinkId(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()) return false;
        try {
            if (value.getAsJsonPrimitive().isNumber()) {
                double d = value.getAsDouble();
                return !Double.isNaN(d) && !Double.isInfinite(d);
            }
            return !value.getAsString().trim().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ─── 业务接口 ───

    /** 帖子树（帖子详情 + 首屏评论）。 */
    public JsonObject getPostTree(String linkId, int offset, int limit, String sortFilter) {
        Map<String, String> params = params("link_id", linkId, "offset", String.valueOf(offset),
                "limit", String.valueOf(limit > 0 ? limit : 100));
        if (sortFilter != null && !sortFilter.isEmpty()) params.put("sort_filter", sortFilter);
        JsonElement result = get("/bbs/app/link/tree", params);
        String endpoint = "帖子详情";
        JsonObject obj = requireObject(result, endpoint, "result");
        JsonObject link = requireObject(obj.get("link"), endpoint, "link");
        if (!hasLinkId(link.get("linkid"))) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, endpoint + "响应缺少或包含无效字段：link.linkid", false);
        }
        JsonObject user = requireObject(link.get("user"), endpoint, "link.user");
        if (user.get("username") == null || !user.get("username").isJsonPrimitive()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, endpoint + "响应缺少或包含无效字段：link.user.username", false);
        }
        if (obj.has("comments") && !obj.get("comments").isJsonNull()) {
            requireArray(obj.get("comments"), endpoint, "comments");
        }
        return obj;
    }

    /** 某条主评论下的子评论（回复）。 */
    public JsonObject getSubComments(String rootCommentId, String lastval) {
        JsonObject result = requireObject(get("/bbs/app/comment/sub/comments",
                params("root_comment_id", rootCommentId, "lastval", lastval == null ? "" : lastval)), "评论回复", "result");
        JsonArray comments = null;
        if (result.get("comments") != null && result.get("comments").isJsonArray()) comments = result.getAsJsonArray("comments");
        else if (result.get("comment") != null && result.get("comment").isJsonArray()) comments = result.getAsJsonArray("comment");
        if (comments == null) comments = new JsonArray();
        String next = stringField(result, "lastval");
        if (next.isEmpty() && comments.size() > 0) {
            JsonElement last = comments.get(comments.size() - 1);
            if (last.isJsonObject()) next = stringField(last.getAsJsonObject(), "commentid");
        }
        JsonObject out = new JsonObject();
        out.add("comments", comments);
        out.addProperty("lastval", next);
        return out;
    }

    /** 将正文展示图 URL 换成小黑盒原图 URL。 */
    public String getOriginalImageUrl(String imageUrl) {
        JsonElement result = get("/bbs/app/api/original/image", params("url", imageUrl));
        String original = findImageUrl(result);
        if (original == null || original.isEmpty()) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.API, "服务端未返回可用的原图地址", false);
        }
        return original;
    }

    /** 搜索帖子。 */
    public JsonObject searchPosts(String query, int offset, int limit) {
        JsonElement result = get("/bbs/app/api/general/search/v1", params(
                "q", query, "search_type", "link", "is_pull_down", "0",
                "offset", String.valueOf(offset), "limit", String.valueOf(limit), "dw", "800"));
        JsonObject obj = requireObject(result, "搜索结果", "result");
        JsonArray rawItems = requireArray(obj.get("items"), "搜索结果", "items");
        JsonArray items = new JsonArray();
        for (JsonElement element : rawItems) {
            if (element == null || !element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject();
            JsonElement info = item.get("info");
            if (info == null || !info.isJsonObject()) continue;
            String type = stringField(item, "type");
            if (!type.isEmpty() && !"link".equals(type)) continue;
            items.add(info);
        }
        JsonObject out = new JsonObject();
        out.add("items", items);
        out.addProperty("rawCount", rawItems.size());
        out.addProperty("bottomTips", stringField(obj, "bottom_tips"));
        return out;
    }

    /** 话题动态。 */
    public JsonObject getTopicFeeds(long topicId, int offset, int limit) {
        JsonElement result = get("/bbs/app/topic/feeds",
                params("topic_id", String.valueOf(topicId), "offset", String.valueOf(offset), "limit", String.valueOf(limit)));
        JsonObject obj = requireObject(result, "话题动态", "result");
        requireArray(obj.get("links"), "话题动态", "links");
        return obj;
    }

    /** 首页推荐动态。 */
    public JsonObject getFeed(int offset, String pull) {
        JsonElement result = get("/bbs/app/feeds",
                params("offset", String.valueOf(offset), "pull", pull == null ? "0" : pull, "dw", "800"));
        JsonObject obj = requireObject(result, "推荐动态", "result");
        requireArray(obj.get("links"), "推荐动态", "links");
        return obj;
    }

    /** 话题分类。 */
    public JsonObject getTopicCategories() {
        JsonElement result = get("/bbs/app/topic/categories", null);
        return requireObject(result, "话题分类", "result");
    }

    /** 收藏 / 取消收藏（切换型写接口）。 */
    public void favouritePost(String linkId) {
        post("/bbs/app/link/favour", params("link_id", linkId), params("link_id", linkId));
    }

    /** 互动消息：comment / award / follow / mention。 */
    public JsonObject getInteractionMessages(String kind, int offset, int limit) {
        Map<String, String> params = params("offset", String.valueOf(offset), "limit", String.valueOf(limit), "no_more", "false");
        switch (kind) {
            case "comment" -> params.put("list_type", "0");
            case "award" -> params.put("list_type", "1");
            case "follow" -> params.put("message_type", "4");
            default -> params.put("message_type", "16");
        }
        JsonObject obj = requireObject(get("/bbs/app/user/message", params), "互动消息", "result");
        requireArray(obj.get("messages"), "互动消息", "messages");
        return obj;
    }

    /** 服务端默认收藏夹。 */
    public FavouritesPage getFavouriteLinks(int offset, int limit) {
        JsonElement result = get("/bbs/app/profile/fav/folder/v2/links", params(
                "enable_new_style_collect", "1", "dw", "800", "offset", String.valueOf(offset), "limit", String.valueOf(limit)));
        JsonObject obj = requireObject(result, "收藏", "result");
        JsonArray links = new JsonArray();
        List<String> seen = new ArrayList<>();
        JsonElement linksEl = obj.get("links");
        if (linksEl != null && linksEl.isJsonArray()) {
            for (JsonElement element : linksEl.getAsJsonArray()) {
                if (element == null || !element.isJsonObject()) continue;
                JsonObject wrapper = element.getAsJsonObject();
                if ("1".equals(stringField(wrapper, "is_deleted"))) continue;
                JsonElement linkEl = wrapper.get("link");
                if (linkEl == null || !linkEl.isJsonObject()) continue;
                JsonObject link = linkEl.getAsJsonObject();
                JsonElement idEl = link.get("linkid");
                if (!hasLinkId(idEl)) continue;
                String key = idEl.getAsString();
                if (seen.contains(key)) continue;
                seen.add(key);
                links.add(link);
            }
        }
        Boolean hasNext = MessageState.hasNextPage(obj.get("has_next"));
        return new FavouritesPage(links, Boolean.TRUE.equals(hasNext));
    }

    public static final class FavouritesPage {
        public final JsonArray links;
        public final boolean hasMore;

        FavouritesPage(JsonArray links, boolean hasMore) {
            this.links = links;
            this.hasMore = hasMore;
        }
    }

    /** 官方消息。 */
    public JsonObject getOfficialMessages(int offset, int limit, String lastval) {
        return requireObject(get("/bbs/notify/official_msg_v2/list", params(
                "offset", String.valueOf(offset), "limit", String.valueOf(limit), "lastval", lastval == null ? "" : lastval)),
                "官方消息", "result");
    }

    /** 已关注游戏的优惠消息。 */
    public JsonObject getDiscountMessages(int offset, String lastTimestamp) {
        Map<String, String> params = params("message_type", "8", "offset", String.valueOf(offset));
        if (lastTimestamp != null && !lastTimestamp.isEmpty()) params.put("last_timestamp", lastTimestamp);
        return requireObject(get("/bbs/app/user/discount_message_v2", params), "游戏优惠", "result");
    }

    // ─── 扫码登录 ───

    private static final class AnonymousResponse {
        final JsonObject payload;
        final Map<String, String> cookies;

        AnonymousResponse(JsonObject payload, Map<String, String> cookies) {
            this.payload = payload;
            this.cookies = cookies;
        }
    }

    private AnonymousResponse anonymousGet(String path, Map<String, String> params, Map<String, String> cookies) {
        try {
            RawResponse response = send("GET", path, params, null, cookieHeader(cookies), true);
            if (response.status >= 400) {
                throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "二维码登录请求失败(HTTP " + response.status + ")", false);
            }
            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(response.body);
            } catch (JsonParseException e) {
                throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE,
                        "解析二维码登录响应失败: " + truncate(response.body, 200), false);
            }
            if (parsed == null || !parsed.isJsonObject()) {
                throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "解析二维码登录响应失败", false);
            }
            return new AnonymousResponse(parsed.getAsJsonObject(), response.cookies);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HeyBoxApiException(HeyBoxApiException.Kind.NETWORK, "二维码登录请求被中断", false);
        } catch (IOException e) {
            HeyBoxApiException translated = translateNetworkError(e);
            throw new HeyBoxApiException(translated.getKind(), "二维码登录" + translated.getMessage(), translated.isRetryable());
        }
    }

    private static String payloadMsg(JsonObject payload) {
        return stringField(payload, "msg");
    }

    private static String payloadStatus(JsonObject payload) {
        return stringField(payload, "status");
    }

    private static JsonObject payloadResult(JsonObject payload) {
        JsonElement result = payload.get("result");
        return result != null && result.isJsonObject() ? result.getAsJsonObject() : new JsonObject();
    }

    /** 创建二维码登录会话。 */
    public QrLoginSession startQrLogin() {
        AnonymousResponse response = anonymousGet("/account/get_qrcode_url/", new LinkedHashMap<>(), new LinkedHashMap<>());
        if (!"ok".equals(payloadStatus(response.payload))) {
            String msg = payloadMsg(response.payload);
            throw new HeyBoxApiException(HeyBoxApiException.Kind.API,
                    "获取二维码失败: " + (msg.isEmpty() ? payloadStatus(response.payload) : msg), false);
        }
        JsonObject result = payloadResult(response.payload);
        String qrContent = firstNonEmpty(stringField(result, "qr_url"), stringField(result, "qrcode"), stringField(result, "url"));
        if (qrContent.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "二维码响应缺少二维码地址", false);

        Map<String, String> pollParams = new LinkedHashMap<>();
        try {
            URI uri = URI.create(qrContent);
            String rawQuery = uri.getRawQuery();
            if (rawQuery != null && !rawQuery.isEmpty()) {
                for (String pair : rawQuery.split("&")) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String key = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
                    String value = eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
                    pollParams.put(key, value);
                }
            }
        } catch (RuntimeException e) {
            throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "二维码地址格式无效", false);
        }
        if (pollParams.isEmpty()) throw new HeyBoxApiException(HeyBoxApiException.Kind.RESPONSE, "二维码响应缺少轮询参数", false);

        double rawExpiry = firstNumber(result, 120.0, "expire", "expires_in");
        double ttlSeconds;
        if (rawExpiry > 10_000_000_000D) ttlSeconds = (rawExpiry - System.currentTimeMillis()) / 1000.0;
        else if (Double.isFinite(rawExpiry)) ttlSeconds = rawExpiry;
        else ttlSeconds = 120.0;
        ttlSeconds = Math.max(10.0, Math.min(ttlSeconds, 600.0));

        QrLoginSession session = new QrLoginSession();
        session.qrContent = qrContent;
        session.expiresAt = System.currentTimeMillis() + (long) (ttlSeconds * 1000);
        session.pollParams.putAll(pollParams);
        session.cookies.putAll(response.cookies);
        return session;
    }

    /** 查询扫码状态；成功时返回可直接保存的完整 Cookie Header。 */
    public QrLoginStatus pollQrLogin(QrLoginSession session) {
        long remaining = Math.max(0, (long) Math.ceil((session.expiresAt - System.currentTimeMillis()) / 1000.0));
        if (remaining == 0) return new QrLoginStatus(QrState.EXPIRED, "二维码已过期", 0, null, null);

        AnonymousResponse response = anonymousGet("/account/qr_state/", session.pollParams, session.cookies);
        session.cookies.putAll(response.cookies);
        JsonObject result = payloadResult(response.payload);
        String message = firstNonEmpty(stringField(result, "error_msg"), stringField(result, "message"),
                stringField(result, "msg"), payloadMsg(response.payload));
        String marker = firstNonEmpty(stringField(result, "error"), stringField(result, "err"),
                stringField(result, "state"), stringField(result, "status")).trim().toLowerCase(Locale.ROOT);

        if (marker.equals("ok") || marker.equals("success") || marker.equals("confirmed") || marker.equals("2")) {
            String[] identity = mergeLoginFields(session.cookies, result);
            String cookieValue = cookieHeader(session.cookies);
            if (!validateCookie(cookieValue)) {
                return new QrLoginStatus(QrState.FAILED, "登录成功响应未包含可用凭证，请重新扫码", remaining, null, null);
            }
            return new QrLoginStatus(QrState.SUCCESS, "登录成功", remaining, cookieValue, identity[1]);
        }
        if (marker.equals("scanned") || marker.equals("ready") || marker.equals("confirm") || marker.equals("1")) {
            return new QrLoginStatus(QrState.SCANNED, message.isEmpty() ? "已扫码，请在手机上确认登录" : message, remaining, null, null);
        }
        if (marker.equals("expired") || marker.equals("timeout") || marker.equals("3")
                || message.contains("过期") || message.contains("失效") || message.contains("超时")) {
            return new QrLoginStatus(QrState.EXPIRED, message.isEmpty() ? "二维码已过期" : message, 0, null, null);
        }
        if (marker.equals("failed") || marker.equals("error") || marker.equals("-1")) {
            return new QrLoginStatus(QrState.FAILED, message.isEmpty() ? "扫码登录失败" : message, remaining, null, null);
        }
        return new QrLoginStatus(QrState.WAITING, message.isEmpty() ? "请使用小黑盒 App 扫码" : message, remaining, null, null);
    }

    /** 将登录结果中的用户字段合并进 Cookie；返回 [userId, nickname]。 */
    private static String[] mergeLoginFields(Map<String, String> cookies, JsonObject result) {
        List<JsonObject> sources = new ArrayList<>();
        sources.add(result);
        for (String key : new String[]{"user", "account", "profile"}) {
            JsonElement el = result.get(key);
            if (el != null && el.isJsonObject()) sources.add(el.getAsJsonObject());
        }
        java.util.function.Function<String[], String> first = keys -> {
            for (JsonObject source : sources) {
                for (String key : keys) {
                    String value = stringField(source, key);
                    if (!value.isEmpty()) return value;
                }
            }
            return "";
        };
        String userId = first.apply(new String[]{"heybox_id", "user_heybox_id", "heyboxid", "userid", "user_id", "uid", "id"});
        String pkey = first.apply(new String[]{"pkey", "user_pkey", "key"});
        String token = first.apply(new String[]{"x_xhh_tokenid"});
        if (!userId.isEmpty() && !cookies.containsKey("heybox_id")) cookies.put("heybox_id", userId);
        if (!pkey.isEmpty() && !cookies.containsKey("pkey") && !cookies.containsKey("user_pkey")) cookies.put("pkey", pkey);
        if (!token.isEmpty() && !cookies.containsKey("x_xhh_tokenid")) cookies.put("x_xhh_tokenid", token);
        String nickname = first.apply(new String[]{"nickname", "username", "name"});
        return new String[]{userId, nickname};
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) if (value != null && !value.isEmpty()) return value;
        return "";
    }

    private static double firstNumber(JsonObject obj, double fallback, String... keys) {
        for (String key : keys) {
            JsonElement el = obj.get(key);
            if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) continue;
            try {
                double value = Double.parseDouble(el.getAsString().trim());
                if (Double.isFinite(value)) return value;
            } catch (NumberFormatException ignored) {
                // 尝试下一个字段
            }
        }
        return fallback;
    }

    /** 从原图接口的多种响应形态中提取第一个 HTTPS 图片地址。 */
    private static String findImageUrl(JsonElement value) {
        if (value == null || value.isJsonNull()) return "";
        if (value.isJsonPrimitive()) {
            String text = value.getAsString().trim();
            if (text.isEmpty()) return "";
            if (text.regionMatches(true, 0, "https://", 0, 8)) return text;
            if (text.startsWith("{") || text.startsWith("[") || text.startsWith("\"")) {
                try {
                    return findImageUrl(JsonParser.parseString(text));
                } catch (JsonParseException e) {
                    return "";
                }
            }
            return "";
        }
        if (value.isJsonArray()) {
            for (JsonElement item : value.getAsJsonArray()) {
                String url = findImageUrl(item);
                if (!url.isEmpty()) return url;
            }
            return "";
        }
        if (value.isJsonObject()) {
            JsonObject obj = value.getAsJsonObject();
            for (String key : new String[]{"imgs", "original", "url", "img", "image"}) {
                String url = findImageUrl(obj.get(key));
                if (!url.isEmpty()) return url;
            }
        }
        return "";
    }

    public static Gson gson() {
        return GSON;
    }
}
