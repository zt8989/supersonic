package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import org.junit.Assert;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Issue #27: missing chatApp / chatModelConfig must fail with an explicit business exception
 * instead of a bare NPE.
 */
class OnePassSCSqlGenStrategyTest {

    @Test
    void testNullChatAppConfigThrowsBusinessException() {
        LLMReq llmReq = new LLMReq();
        try {
            OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq);
            Assert.fail("expect InvalidArgumentException");
        } catch (InvalidArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("S2SQL_PARSER"));
        }
    }

    @Test
    void testChatAppWithoutModelConfigThrowsBusinessException() {
        LLMReq llmReq = new LLMReq();
        Map<String, ChatApp> chatAppConfig = new HashMap<>();
        chatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, ChatApp.builder().build());
        llmReq.setChatAppConfig(chatAppConfig);
        try {
            OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq);
            Assert.fail("expect InvalidArgumentException");
        } catch (InvalidArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("S2SQL_PARSER"));
        }
    }

    @Test
    void testValidChatAppConfigResolved() {
        LLMReq llmReq = new LLMReq();
        Map<String, ChatApp> chatAppConfig = new HashMap<>();
        ChatApp chatApp = ChatApp.builder().chatModelConfig(new ChatModelConfig()).build();
        chatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, chatApp);
        llmReq.setChatAppConfig(chatAppConfig);
        Assert.assertSame(chatApp, OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq));
    }

    /**
     * Acceptance item 23 (chatbi Q2): the prompt schema exposes PrimaryKeyField, which invites the
     * LLM to append ORDER BY id on aggregate queries. The instruction must explicitly forbid it.
     */
    @Test
    void testInstructionGuardsAgainstInvalidOrderBy() {
        String instruction = OnePassSCSqlGenStrategy.INSTRUCTION;
        Assert.assertTrue("instruction should forbid unconditional ORDER BY",
                instruction.contains("DO NOT add ORDER BY"));
        Assert.assertTrue("instruction should forbid ordering by the primary key",
                instruction.toLowerCase().contains("never use order by on the primary key"));
        Assert.assertTrue("instruction should restrict ORDER BY to grouped/aggregate columns",
                instruction.contains("grouped columns or aggregate columns"));
    }
}
