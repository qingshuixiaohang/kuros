package com.kuros.kurosbackend.search.cdc;

import com.kuros.kurosbackend.search.ReindexBarrier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CDC 消费决策服务单测（Issue #208，失败记录与重放）：验证「失败消息不得被静默确认」的核心判定逻辑。
 *
 * <p>seam：{@link PostCdcConsumeService#consume(FlatMessage, int)}——给定一条已反序列化的变更与当前重投次数，
 * 返回消费状态（SUCCESS 确认 / SUSPEND 挂起重投）。这是消费配置层（{@code MessageListenerOrderly}）调用的
 * 唯一决策点，故用 mock {@link PostCdcHandler} + {@link PostCdcFailureService} 做纯单测，无需 broker/ES/DB。
 *
 * <p>覆盖的失败路径（对齐任务要求）：业务处理异常（用户服务不可用/ES 写失败等）的有限重试与记录，
 * 记录失败也失败时不得静默确认，空消息守卫。反序列化失败路径在监听器层处理（无 FlatMessage 可传），
 * 由 {@code PostCdcConsumerComponentTest} 覆盖。
 *
 * <p>红→绿：先写此测试驱动 {@link PostCdcConsumeService} 的实现。
 */
@ExtendWith(MockitoExtension.class)
class PostCdcConsumeServiceTest {

    private static final String POST_ID = "10000000-0000-0000-0000-000000000001";
    private static final int MAX_RECONSUME = 3;

    @Mock
    PostCdcHandler handler;

    @Mock
    PostCdcFailureService failureService;

    @Mock
    ReindexBarrier reindexBarrier;

    PostCdcConsumeService consumeService;

    @BeforeEach
    void setUp() {
        // 显式注入上限，避免 @Value 在纯单测中无法装配
        consumeService = new PostCdcConsumeService(handler, failureService, reindexBarrier, MAX_RECONSUME);
        // 默认非排空：Mockito mock 的 boolean 默认返回 false，无需 stub。
    }

    private FlatMessage message() {
        return new FlatMessage("kuros", "posts", "UPDATE", List.of(Map.of("id", POST_ID)));
    }

    /** 处理成功：确认（SUCCESS），不记录失败。 */
    @Test
    void 处理成功返回确认且不记录失败() {
        ConsumeStatus status = consumeService.consume(message(), 0);

        assertThat(status).isEqualTo(ConsumeStatus.SUCCESS);
        verify(handler).handle(any(FlatMessage.class));
        verify(failureService, never()).recordFailure(any(), anyString(), anyInt());
    }

    /** 空消息守卫：直接确认，不触碰 handler/失败记录。 */
    @Test
    void 空消息直接确认不触碰处理与记录() {
        assertThat(consumeService.consume(null, 0)).isEqualTo(ConsumeStatus.SUCCESS);
        verify(handler, never()).handle(any());
        verify(failureService, never()).recordFailure(any(), anyString(), anyInt());
    }

    /** 处理异常且重投次数未达上限：挂起重投（SUSPEND），不记录失败——实现有限次数自动重试。 */
    @Test
    void 处理异常未达上限挂起重投不记录失败() {
        doThrow(new IllegalStateException("ES 写失败")).when(handler).handle(any(FlatMessage.class));

        ConsumeStatus status = consumeService.consume(message(), MAX_RECONSUME - 1);

        assertThat(status).isEqualTo(ConsumeStatus.SUSPEND);
        verify(failureService, never()).recordFailure(any(), anyString(), anyInt());
    }

    /**
     * 处理异常且重投次数达上限：记录失败任务后确认（SUCCESS）——不再无限挂起，
     * 失败已落库可由管理员重放，故非「静默确认」（有记录 + 告警）。
     */
    @Test
    void 处理异常达上限记录失败后确认不再无限挂起() {
        doThrow(new IllegalStateException("用户服务不可用")).when(handler).handle(any(FlatMessage.class));

        ConsumeStatus status = consumeService.consume(message(), MAX_RECONSUME);

        assertThat(status).isEqualTo(ConsumeStatus.SUCCESS);
        verify(failureService).recordFailure(eq(message()), eq("java.lang.IllegalStateException"), eq(MAX_RECONSUME));
    }

    /**
     * 记录失败本身也失败（如 DB 不可用）：保持挂起（SUSPEND）而非确认——
     * 失败未落库时确认即静默丢失，必须继续重试直到能记录或处理成功。
     */
    @Test
    void 记录失败也失败时保持挂起不得静默确认() {
        doThrow(new IllegalStateException("ES 写失败")).when(handler).handle(any(FlatMessage.class));
        doThrow(new IllegalStateException("DB 不可用")).when(failureService)
                .recordFailure(any(), anyString(), anyInt());

        ConsumeStatus status = consumeService.consume(message(), MAX_RECONSUME);

        assertThat(status).as("记录失败失败时不得确认，应继续挂起重试").isEqualTo(ConsumeStatus.SUSPEND);
    }

    /**
     * 重建排空期间（Issue #209）：不消费、不确认，返回挂起（SUSPEND）——
     * 让消息留在队列积压，待重建切换后恢复消费追平，避免排空期间更新写入旧索引。
     */
    @Test
    void 重建排空期间挂起不消费不确认() {
        when(reindexBarrier.isDraining()).thenReturn(true);

        ConsumeStatus status = consumeService.consume(message(), 0);

        assertThat(status).as("排空期间应挂起，不消费不确认").isEqualTo(ConsumeStatus.SUSPEND);
        verify(handler, never()).handle(any(FlatMessage.class));
        verify(failureService, never()).recordFailure(any(), anyString(), anyInt());
    }
}
