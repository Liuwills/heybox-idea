package com.heybox.idea;

import com.heybox.idea.core.HeyBoxClient;
import com.heybox.idea.core.MessageState;
import com.heybox.idea.core.Signature;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 离线单元测试：签名算法与消息状态归一化与 heybox 参考实现保持一致。 */
public class CoreLogicTest {

    @Test
    public void signatureMatchesReferenceVectorOne() {
        Signature.Value value = Signature.generateFor(
                "/bbs/app/api/search/welcome_page/v2",
                1_783_145_668L,
                "9ABE456915A70B7A5E91FBE5BBB3E495");
        assertEquals("U2XZI47", value.hkey);
        assertEquals(1_783_145_668L, value.time);
        assertEquals("9ABE456915A70B7A5E91FBE5BBB3E495", value.nonce);
    }

    @Test
    public void signatureMatchesReferenceVectorTwo() {
        Signature.Value value = Signature.generateFor(
                "/bbs/app/link/tree",
                1_000_000L,
                "TESTNONCE1234567890123456789012");
        assertEquals("021TS00", value.hkey);
    }

    @Test
    public void generatedSignatureHasExpectedShape() {
        Signature.Value value = Signature.generate("/bbs/app/link/tree");
        assertEquals(7, value.hkey.length());
        assertTrue(value.nonce.matches("^[A-F0-9]{32}$"));
        assertTrue(value.time > 0);
    }

    @Test
    public void cookieValidationAndIdExtraction() {
        assertTrue(HeyBoxClient.validateCookie("heybox_id=12345; pkey=abc"));
        assertTrue(HeyBoxClient.validateCookie("x_xhh_tokenid=xyz"));
        assertFalse(HeyBoxClient.validateCookie(""));
        assertFalse(HeyBoxClient.validateCookie("foo=bar"));
        assertEquals("12345", HeyBoxClient.extractHeyboxId("heybox_id=12345; pkey=abc"));
        assertEquals("777", HeyBoxClient.extractHeyboxId("user_heybox_id=777; x_xhh_tokenid=t"));
        assertEquals("", HeyBoxClient.extractHeyboxId("pkey=abc"));
    }

    @Test
    public void readStateNormalization() {
        assertEquals(MessageState.ReadState.UNREAD, MessageState.getReadState(msg("\"is_unread\": 1")));
        assertEquals(MessageState.ReadState.READ, MessageState.getReadState(msg("\"is_unread\": \"0\"")));
        assertEquals(MessageState.ReadState.UNREAD, MessageState.getReadState(msg("\"is_read\": \"0\"")));
        assertEquals(MessageState.ReadState.READ, MessageState.getReadState(msg("\"has_read\": true")));
        assertEquals(MessageState.ReadState.UNREAD, MessageState.getReadState(msg("\"read_status\": \"unread\"")));
        assertEquals(MessageState.ReadState.READ, MessageState.getReadState(msg("\"read_status\": \"read\"")));
        assertEquals(MessageState.ReadState.UNKNOWN, MessageState.getReadState(msg("\"is_unread\": \"maybe\"")));
        assertEquals(MessageState.ReadState.UNKNOWN, MessageState.getReadState(new JsonObject()));
    }

    @Test
    public void nextPageNormalization() {
        assertEquals(Boolean.TRUE, MessageState.hasNextPage(JsonParser.parseString("\"1\"")));
        assertEquals(Boolean.TRUE, MessageState.hasNextPage(JsonParser.parseString("1")));
        assertEquals(Boolean.TRUE, MessageState.hasNextPage(JsonParser.parseString("true")));
        assertEquals(Boolean.FALSE, MessageState.hasNextPage(JsonParser.parseString("\"0\"")));
        assertEquals(Boolean.FALSE, MessageState.hasNextPage(JsonParser.parseString("false")));
        assertNull(MessageState.hasNextPage(JsonParser.parseString("\"unknown\"")));
        assertNull(MessageState.hasNextPage(null));
    }

    private static JsonObject msg(String fields) {
        return JsonParser.parseString("{" + fields + "}").getAsJsonObject();
    }
}
