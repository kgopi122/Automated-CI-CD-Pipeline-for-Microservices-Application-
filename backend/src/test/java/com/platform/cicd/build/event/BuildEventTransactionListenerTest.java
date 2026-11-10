package com.platform.cicd.build.event;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class BuildEventTransactionListenerTest {

    private AnnotationConfigApplicationContext context;
    private PlatformTransactionManager transactionManager;
    private ApplicationEventPublisher eventPublisher;
    private static BuildEventStreamService mockStreamService;

    static class StubTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() throws TransactionException {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class TestConfig {
        @Bean
        public PlatformTransactionManager transactionManager() {
            StubTransactionManager tm = new StubTransactionManager();
            tm.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_ALWAYS);
            return tm;
        }

        @Bean
        public BuildEventStreamService buildEventStreamService() {
            return mockStreamService;
        }
    }

    @BeforeEach
    void setUp() {
        mockStreamService = mock(BuildEventStreamService.class);
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        transactionManager = context.getBean(PlatformTransactionManager.class);
        eventPublisher = context;
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    @DisplayName("Should invoke transactional listener after commit")
    void eventPublished_afterCommit() {
        TransactionStatus status = transactionManager.getTransaction(new DefaultTransactionDefinition());

        InternalBuildDomainEvent domainEvent = new InternalBuildDomainEvent(
                1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "SUCCESS"));

        eventPublisher.publishEvent(domainEvent);

        // Before commit, listener callback should not have executed on mockStreamService
        verify(mockStreamService, never()).onTransactionalBuildEvent(any());

        // Commit transaction
        transactionManager.commit(status);

        // After commit, event listener MUST be invoked
        verify(mockStreamService).onTransactionalBuildEvent(eq(domainEvent));
    }

    @Test
    @DisplayName("Should suppress transactional listener after rollback")
    void eventSuppressed_afterRollback() {
        TransactionStatus status = transactionManager.getTransaction(new DefaultTransactionDefinition());

        InternalBuildDomainEvent domainEvent = new InternalBuildDomainEvent(
                1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "FAILED"));

        eventPublisher.publishEvent(domainEvent);

        // Rollback transaction
        transactionManager.rollback(status);

        // After rollback, listener callback must NEVER be invoked
        verify(mockStreamService, never()).onTransactionalBuildEvent(any());
    }
}
