package com.heybox.idea.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/** 消息已读/分页字段归一化（移植自 heybox 参考实现 src/utils/messageState.ts）。 */
public final class MessageState {

    public enum ReadState {UNREAD, READ, UNKNOWN}

    private MessageState() {
    }

    private static String valueOf(JsonElement value) {
        if (value == null || value.isJsonNull()) return "";
        return value.getAsString().trim().toLowerCase(Locale.ROOT);
    }

    private static Boolean booleanState(String text) {
        switch (text) {
            case "1":
            case "true":
            case "yes":
            case "unread":
                return Boolean.TRUE;
            case "0":
            case "false":
            case "no":
            case "read":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    private static JsonElement field(JsonObject obj, String name) {
        if (obj == null) return null;
        JsonElement e = obj.get(name);
        return e == null || e.isJsonNull() ? null : e;
    }

    /**
     * 服务端同时使用正向（is_unread）和反向（is_read）字段。只有可识别的值才具有确定含义，
     * 未知值保持 UNKNOWN，避免错误地显示未读标记。
     */
    public static ReadState getReadState(JsonObject message) {
        for (String name : new String[]{"is_unread", "unread"}) {
            JsonElement field = field(message, name);
            if (field == null) continue;
            Boolean state = booleanState(valueOf(field));
            if (state != null) return state ? ReadState.UNREAD : ReadState.READ;
        }
        for (String name : new String[]{"is_read", "has_read"}) {
            JsonElement field = field(message, name);
            if (field == null) continue;
            Boolean state = booleanState(valueOf(field));
            if (state != null) return state ? ReadState.READ : ReadState.UNREAD;
        }
        JsonElement readStatus = field(message, "read_status");
        if (readStatus != null) {
            String text = valueOf(readStatus);
            if (text.equals("unread")) return ReadState.UNREAD;
            if (text.equals("read")) return ReadState.READ;
            Boolean state = booleanState(text);
            if (state != null) return state ? ReadState.READ : ReadState.UNREAD;
        }
        return ReadState.UNKNOWN;
    }

    public static boolean isUnread(JsonObject message) {
        return getReadState(message) == ReadState.UNREAD;
    }

    /** 统一常见的布尔、数字和字符串分页字段；未知值返回 null。 */
    public static Boolean hasNextPage(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        return booleanState(valueOf(value));
    }
}
