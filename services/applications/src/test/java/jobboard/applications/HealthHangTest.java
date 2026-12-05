package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import jobboard.applications.web.DbPing;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A database check that hangs and ignores interrupts. The first call is cut at 2 s; later calls must answer 503 at once
 * (no second ping queued behind the hung one), and recovery to 200 must follow the release.
 */
@AutoConfigureMockMvc
@Tag("integration")
class HealthHangTest extends AbstractAppTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DbPing dbPing;

    final CountDownLatch release = new CountDownLatch(1);
    final AtomicInteger pings = new AtomicInteger();

    @AfterEach
    void releaseAndRestore() {
        release.countDown();
        reset(dbPing);
    }

    @Test
    void hungPingNeverQueuesMorePingsAndRecoversWhenItEnds() throws Exception {
        doAnswer(invocation -> {
            pings.incrementAndGet();
            boolean interrupted = false;
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted = true; // keep hanging: the check ignores interrupts
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(dbPing).ping();

        mvc.perform(get("/health")).andExpect(status().isServiceUnavailable()); // cut at 2 s

        for (int i = 0; i < 10; i++) {
            long start = System.nanoTime();
            mvc.perform(get("/health")).andExpect(status().isServiceUnavailable());
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertThat(elapsedMs).as("call %d must answer at once", i).isLessThan(1_000L);
        }
        assertThat(pings.get()).isEqualTo(1);

        release.countDown();
        doAnswer(invocation -> null).when(dbPing).ping();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (true) {
            int status = mvc.perform(get("/health")).andReturn().getResponse().getStatus();
            if (status == 200) {
                break;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("health did not recover to 200 after the hung check ended");
            }
            Thread.sleep(50);
        }
    }
}
