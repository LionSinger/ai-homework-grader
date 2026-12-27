package com.grader.service;

import com.grader.common.FlowCancelledException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlowCancelServiceTest {

    @Test
    void shouldMarkTokenCancelledAndRemoveOnUnregister() {
        FlowCancelService service = new FlowCancelService();
        FlowCancelService.CancelToken token = service.register(
                FlowCancelService.FlowType.GRADING, 1L, "g1");
        assertThat(service.isCancelled(token)).isFalse();

        assertThat(service.cancel(FlowCancelService.FlowType.GRADING, 1L, false)).isEqualTo(1);
        assertThat(service.isCancelled(token)).isTrue();
        assertThatThrownBy(() -> service.checkCancelled(token, "批改已终止"))
                .isInstanceOf(FlowCancelledException.class)
                .hasMessage("批改已终止");

        service.unregister(token);
        assertThat(service.cancel(FlowCancelService.FlowType.GRADING, 1L, false)).isZero();
        assertThat(service.cancel(FlowCancelService.FlowType.ORIENTATION, 1L, false)).isZero();
    }

    @Test
    void shouldInterruptRegisteredWorkerThread() throws Exception {
        FlowCancelService service = new FlowCancelService();
        CountDownLatch registered = new CountDownLatch(1);
        AtomicReference<FlowCancelService.CancelToken> tokenRef = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            FlowCancelService.CancelToken token = service.register(
                    FlowCancelService.FlowType.PAPER_ANALYSIS, 2L, "paper");
            tokenRef.set(token);
            registered.countDown();
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        worker.start();
        assertThat(registered.await(2, TimeUnit.SECONDS)).isTrue();

        assertThat(service.cancel(FlowCancelService.FlowType.PAPER_ANALYSIS, 2L, true)).isEqualTo(1);
        worker.join(2000);
        assertThat(worker.isAlive()).isFalse();
        assertThat(interrupted.get()).isTrue();
        assertThat(tokenRef.get().isCancelled()).isTrue();
    }

    @Test
    void shouldNotInterruptWhenInterruptDisabled() {
        FlowCancelService service = new FlowCancelService();
        FlowCancelService.CancelToken token = service.register(
                FlowCancelService.FlowType.ORIENTATION, 3L, "upload");
        service.cancel(FlowCancelService.FlowType.ORIENTATION, 3L, false);
        assertThat(token.isCancelled()).isTrue();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
