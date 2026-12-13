package com.ledgerguard.outbox;

import com.ledgerguard.shared.AuditHelper;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class OutboxRelaySchedulerTest {

    private ApplicationContextRunner newContextRunner() {
        return new ApplicationContextRunner()
                .withBean(OutboxEventRepository.class, () -> mock(OutboxEventRepository.class))
                .withBean(OutboxTransport.class, () -> mock(OutboxTransport.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(AuditHelper.class, AuditHelper::new)
                .withUserConfiguration(OutboxRelayWorker.class, OutboxRelayScheduler.class);
    }

    @Test
    void schedulerBeanIsPresentByDefaultWithExpectedAnnotations() throws NoSuchMethodException {
        newContextRunner().run(context -> {
            assertThat(context).hasSingleBean(OutboxRelayWorker.class);
            assertThat(context).hasSingleBean(OutboxRelayScheduler.class);
            assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks()).isNotEmpty();
        });

        Method workerMethod = OutboxRelayWorker.class.getMethod("relayPendingEvents");
        assertThat(workerMethod.isAnnotationPresent(Scheduled.class)).isFalse();
        assertThat(workerMethod.isAnnotationPresent(Transactional.class)).isTrue();

        Method pollMethod = OutboxRelayScheduler.class.getDeclaredMethod("poll");
        Scheduled scheduled = pollMethod.getAnnotation(Scheduled.class);
        assertThat(scheduled).isNotNull();
        assertThat(scheduled.fixedDelayString()).isEqualTo("${ledgerguard.outbox.poll-ms:500}");
    }

    @Test
    void schedulerBeanIsAbsentWhenSchedulingDisabledEvenIfExternalSchedulingEnabled() {
        newContextRunner()
                .withUserConfiguration(ExternalSchedulingConfig.class)
                .withPropertyValues("ledgerguard.outbox.scheduling-enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(OutboxRelayWorker.class);
                    assertThat(context).doesNotHaveBean(OutboxRelayScheduler.class);
                    assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks()).isEmpty();
                });
    }

    @Test
    void schedulerBeanIsAbsentWhenOutboxDisabled() {
        newContextRunner()
                .withPropertyValues(
                        "ledgerguard.outbox.enabled=false",
                        "ledgerguard.outbox.scheduling-enabled=true"
                )
                .run(context -> {
                    assertThat(context).doesNotHaveBean(OutboxRelayWorker.class);
                    assertThat(context).doesNotHaveBean(OutboxRelayScheduler.class);
                });
    }

    @Test
    void pollDelegatesToOutboxRelayWorker() {
        OutboxRelayWorker worker = mock(OutboxRelayWorker.class);
        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(worker);

        scheduler.poll();

        verify(worker).relayPendingEvents();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class ExternalSchedulingConfig {
    }
}
