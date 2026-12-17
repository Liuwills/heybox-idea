package com.heybox.idea.core;

/** 可展示给用户、同时供请求重试策略判断的 API 错误类型。 */
public class HeyBoxApiException extends RuntimeException {

    public enum Kind {
        AUTHENTICATION, CAPTCHA, RATE_LIMIT, SERVER, TIMEOUT, NETWORK, RESPONSE, API
    }

    private final Kind kind;
    private final boolean retryable;

    public HeyBoxApiException(Kind kind, String message, boolean retryable) {
        super(message);
        this.kind = kind;
        this.retryable = retryable;
    }

    public Kind getKind() {
        return kind;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public boolean isAuthentication() {
        return kind == Kind.AUTHENTICATION;
    }

    public boolean isCaptcha() {
        return kind == Kind.CAPTCHA;
    }

    /** 将小黑盒业务状态转换为明确的用户提示。 */
    public static HeyBoxApiException fromStatus(String statusValue, String message) {
        String status = statusValue == null ? "unknown" : statusValue.trim().toLowerCase();
        String detail = message == null ? "" : message.trim();
        if (status.equals("login") || status.equals("relogin")) {
            return new HeyBoxApiException(Kind.AUTHENTICATION,
                    "登录状态已失效（" + status + "），Cookie 已过期，请重新扫码登录", false);
        }
        if (status.equals("show_captcha")) {
            return new HeyBoxApiException(Kind.CAPTCHA,
                    "服务端要求人机验证（show_captcha），请在浏览器完成验证后重新扫码登录", false);
        }
        if (status.equals("rate_limit") || status.equals("too_many_requests") || status.equals("429")) {
            return new HeyBoxApiException(Kind.RATE_LIMIT, "请求过于频繁，已自动退避，请稍后重试", true);
        }
        if (status.equals("server_error") || status.equals("system_busy") || status.equals("service_unavailable")) {
            return new HeyBoxApiException(Kind.SERVER, "小黑盒服务暂时异常，已自动重试；请稍后再试", true);
        }
        return new HeyBoxApiException(Kind.API, detail.isEmpty() ? "API 请求失败：" + status : detail, false);
    }

    /** HTTP 层错误与业务响应统一成同一套可读错误。 */
    public static HeyBoxApiException fromHttpStatus(int statusCode) {
        if (statusCode == 429) {
            return new HeyBoxApiException(Kind.RATE_LIMIT, "请求过于频繁，已自动退避，请稍后重试", true);
        }
        if (statusCode >= 500) {
            return new HeyBoxApiException(Kind.SERVER, "小黑盒服务暂时异常（HTTP " + statusCode + "），已自动重试；请稍后再试", true);
        }
        return new HeyBoxApiException(Kind.RESPONSE, "服务器拒绝了请求（HTTP " + statusCode + "），请检查登录状态或稍后重试", false);
    }
}
