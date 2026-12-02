package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 手动决策异步任务的提交与轮询。
 */
class SimDecideLauncherTest {

    @Test
    void submitThenPollReturnsDoneResult() throws Exception {
        SimDecisionService decisionService = mock(SimDecisionService.class);
        SimDecisionService.RoundResult result =
                new SimDecisionService.RoundResult(true, null, 50, 1, 0, 0, List.of("买入 x"), 1234);
        when(decisionService.runRound(anyLong(), eq(false))).thenReturn(result);

        SimDecideLauncher launcher = new SimDecideLauncher(decisionService);
        String roundId = launcher.submit(1L);

        SimDecideLauncher.TaskSnapshot snap = null;
        for (int i = 0; i < 200; i++) {
            snap = launcher.poll(roundId);
            if ("DONE".equals(snap.status())) {
                break;
            }
            Thread.sleep(25);
        }
        assertEquals("DONE", snap.status());
        assertEquals(50, snap.result().scanned(), "DONE 状态必须带完整结果");
    }

    @Test
    void pollUnknownIdReturnsNull() {
        SimDecideLauncher launcher = new SimDecideLauncher(mock(SimDecisionService.class));
        assertNull(launcher.poll("no-such-id"));
    }
}
